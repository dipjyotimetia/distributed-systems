package com.banking.transactionsservice.mandates;

import com.banking.transactionsservice.client.AccountCurrencyClient;
import com.banking.transactionsservice.contract.model.AgentPaymentRequest;
import com.banking.transactionsservice.contract.model.MandateConfirmationRequest;
import com.banking.transactionsservice.contract.model.MandateCreateRequest;
import com.banking.transactionsservice.dto.TransactionResponse;
import com.banking.transactionsservice.dto.TransferRequest;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.mandates.MandatePolicy.Payment;
import com.banking.transactionsservice.mandates.MandatePolicy.Refusal;
import com.banking.transactionsservice.mandates.MandateRepository.PaymentRow;
import com.banking.transactionsservice.repository.TransactionRepository;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.InsufficientFundsException;
import com.banking.transactionsservice.service.TransactionService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Mandate-bound agent payments (docs/specs/ai-agents/design.md section 1).
 *
 * <h2>How a payment stays atomic with the mandate</h2>
 * The spec asks for the mandate check, the transfer and the usage update to share one database transaction. The
 * existing transfer path cannot join one: {@link com.banking.transactionsservice.service.MovementCoordinator} commits
 * its decision row, its ledger row and its outbox row in separate {@code REQUIRES_NEW} transactions around a gRPC
 * call that moves the money. Running that inside a caller's transaction would either hold a pool connection and the
 * mandate lock across the ledger round trip, or commit the transfer before the usage (a crash between the two would
 * let the agent spend the same allowance twice). So the payment is a <em>reservation</em>:
 * <ol>
 *   <li><b>Admit</b> (one transaction): lock the mandate row {@code FOR UPDATE}, verify the signature, run every
 *       check, and insert the usage row (with no transaction id yet), bump {@code used_amount}/{@code used_count}
 *       and set EXHAUSTED at a cap. Commit. Concurrent payments queue on the lock and see the reserved usage, so
 *       the caps hold under any interleaving (and CHECK constraints refuse an overshoot even if this code were
 *       wrong).</li>
 *   <li><b>Transfer</b>: the unchanged {@link TransactionService#transfer} (ownership, fraud, limits, holds,
 *       outbox, idempotency). Nothing of ours is held during this call.</li>
 *   <li><b>Settle</b> (one transaction, mandate locked again): on success set the usage row's transaction id and
 *       log PAYMENT_EXECUTED. On failure, release the reservation (delete the usage row, give the counters back,
 *       drop EXHAUSTED if that was the cap) and log PAYMENT_REFUSED in its own {@code REQUIRES_NEW} transaction.</li>
 * </ol>
 * Failure modes all err towards counting too much, never too little. If the process dies after admit, the usage
 * stays reserved. If the transfer's outcome is unknown (a transaction row exists for the key, e.g. 503 "requires
 * reconciliation") the reservation is kept, and the retry with the same Idempotency-Key finds that row and settles
 * it instead of moving money again. A reservation is only released when the transfer failed <em>and</em> no
 * transaction row exists for the key. Retries are serialised per key: an admitted-but-unsettled row is claimed
 * for {@link #CLAIM_TTL}, during which another attempt gets 503 {@code PAYMENT_IN_PROGRESS}.
 */
@Service
public class MandateService {
    private static final Logger logger = LoggerFactory.getLogger(MandateService.class);
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    static final Duration CONFIRMATION_TTL = Duration.ofMinutes(5);
    /** Longer than the transfer path's worst case (gRPC deadlines plus the two-second settle wait). */
    static final Duration CLAIM_TTL = Duration.ofSeconds(60);

    /** What a payment call produced. {@code replay} is true when the record was settled by an earlier call. */
    public record PaymentOutcome(TransactionResponse transaction, boolean replay) {}

    private sealed interface Admission permits Refused, Completed, InFlight, Admitted {}
    private record Refused(Refusal refusal) implements Admission {}
    private record Completed(Transaction transaction, boolean replay) implements Admission {}
    private record InFlight() implements Admission {}
    private record Admitted() implements Admission {}

    private final MandateRepository mandates;
    private final MandateSigner signer;
    private final TransactionService transactions;
    private final TransactionRepository transactionRepository;
    private final AccountCurrencyClient currencies;
    private final TransactionTemplate tx;
    private final TransactionTemplate isolated;
    private final Clock clock = Clock.systemUTC();

    public MandateService(MandateRepository mandates, MandateSigner signer, TransactionService transactions,
                          TransactionRepository transactionRepository, AccountCurrencyClient currencies,
                          PlatformTransactionManager manager) {
        this.mandates = mandates;
        this.signer = signer;
        this.transactions = transactions;
        this.transactionRepository = transactionRepository;
        this.currencies = currencies;
        this.tx = new TransactionTemplate(manager);
        this.isolated = new TransactionTemplate(manager);
        this.isolated.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // ---- create / read / revoke -------------------------------------------------------------------------------

    public MandateRow create(long userId, MandateCreateRequest request, HttpServletRequest http) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant validUntil = request.getValidUntil() == null ? null
                : request.getValidUntil().toInstant().truncatedTo(ChronoUnit.SECONDS);
        Optional<String> invalid = MandatePolicy.validateNew(request.getFromAccountId(), request.getPayeeAccountIds(),
                request.getCurrency(), request.getMaxAmountPerPayment(), request.getMaxTotalAmount(),
                request.getMaxUses(), request.getStepUpThreshold(), validUntil, request.getPurpose(), now);
        if (invalid.isPresent()) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, MandatePolicy.INVALID, invalid.get());
        }
        // Throws 404 when the caller cannot see the account (the same visibility test the transfer applies to
        // the source account) and 503 when the currency cannot be determined.
        currencies.requirePayable(request.getFromAccountId(), http);
        String accountCurrency = currencies.currencyOf(request.getFromAccountId(), http);
        if (!request.getCurrency().equals(accountCurrency)) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, MandatePolicy.INVALID,
                    "currency must be the currency of the source account (" + accountCurrency + ")");
        }
        var terms = new MandateTerms(UUID.randomUUID(), userId, request.getFromAccountId(),
                request.getPayeeAccountIds().stream().sorted().toList(), request.getCurrency(),
                MandatePolicy.parseDecimal(request.getMaxAmountPerPayment()).orElseThrow(),
                MandatePolicy.parseDecimal(request.getMaxTotalAmount()).orElseThrow(), request.getMaxUses(),
                request.getStepUpThreshold() == null ? null : MandatePolicy.parseDecimal(request.getStepUpThreshold()).orElseThrow(),
                validUntil);
        var row = new MandateRow(terms, request.getPurpose().strip(), MandateRow.ACTIVE, BigDecimal.ZERO.setScale(4), 0,
                signer.sign(terms), now, null);
        tx.executeWithoutResult(status -> {
            mandates.insert(row);
            mandates.event(terms.id(), userId, "MANDATE_CREATED", Map.of("fromAccountId", terms.fromAccountId(),
                    "payeeAccountIds", terms.payeeAccountIds(), "currency", terms.currency(),
                    "maxTotalAmount", MandateTerms.scale4(terms.maxTotalAmount()), "maxUses", terms.maxUses()), null, now);
        });
        return row;
    }

    public List<MandateRow> list(long userId) {
        return mandates.list(userId);
    }

    public MandateRow get(long userId, UUID id) {
        return mandates.find(id, userId).orElseThrow(MandateService::notFound);
    }

    public MandateRow revoke(long userId, UUID id) {
        tx.executeWithoutResult(status -> {
            MandateRow row = mandates.lock(id, userId).orElseThrow(MandateService::notFound);
            if (MandateRow.REVOKED.equals(row.status())) return;
            Instant now = clock.instant();
            mandates.revoke(id, now);
            mandates.event(id, userId, "MANDATE_REVOKED", Map.of("previousStatus", row.status()), null, now);
        });
        return get(userId, id);
    }

    public List<PaymentRow> payments(long userId, UUID id) {
        get(userId, id);
        return mandates.completedPayments(id);
    }

    // ---- step-up confirmation ---------------------------------------------------------------------------------

    public record Confirmation(String token, Instant expiresAt) {}

    public Confirmation confirm(long userId, UUID id, MandateConfirmationRequest request) {
        BigDecimal amount = amount(request.getAmount());
        String run = agentRunId(request.getAgentRunId());
        if (request.getToAccountId() == null || request.getToAccountId() <= 0) {
            throw invalidInput("toAccountId is required");
        }
        Instant now = clock.instant();
        MandateRow row = get(userId, id);
        Refusal refusal = null;
        if (!signer.verify(row.terms(), row.termsSignature())) {
            refusal = new Refusal(HttpStatus.CONFLICT, MandatePolicy.TAMPERED, "The mandate's terms do not match their signature");
        } else if (!now.isBefore(row.terms().validUntil())) {
            refusal = new Refusal(HttpStatus.CONFLICT, MandatePolicy.EXPIRED, "The mandate has expired");
        } else if (!MandateRow.ACTIVE.equals(row.status())) {
            refusal = new Refusal(HttpStatus.CONFLICT, MandatePolicy.INACTIVE, "The mandate is " + row.status());
        } else if (!row.terms().payeeAccountIds().contains(request.getToAccountId())) {
            refusal = new Refusal(HttpStatus.UNPROCESSABLE_ENTITY, MandatePolicy.PAYEE_NOT_ALLOWED,
                    "The payee is not covered by the mandate");
        }
        if (refusal != null) throw coded(refusal);
        Instant expiresAt = now.plus(CONFIRMATION_TTL).truncatedTo(ChronoUnit.SECONDS);
        String token = signer.issueConfirmation(id, userId, request.getToAccountId(), amount, run, expiresAt);
        // The token itself is a bearer credential and never goes into the log.
        mandates.event(id, userId, "CONFIRMATION_ISSUED", Map.of("toAccountId", request.getToAccountId(),
                "amount", MandateTerms.scale4(amount), "expiresAt", expiresAt.toString()), run, now);
        return new Confirmation(token, expiresAt);
    }

    // ---- agent payment ----------------------------------------------------------------------------------------

    public PaymentOutcome pay(long userId, UUID id, AgentPaymentRequest request, String idempotencyKey,
                              HttpServletRequest http) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw invalidInput("Idempotency-Key is required (1 to 128 of A-Z a-z 0-9 . _ : -)");
        }
        if (request.getToAccountId() == null || request.getToAccountId() <= 0) throw invalidInput("toAccountId is required");
        BigDecimal amount = amount(request.getAmount());
        String run = agentRunId(request.getAgentRunId());
        if (request.getCurrency() == null || request.getCurrency().isBlank()) throw invalidInput("currency is required");
        if (request.getDescription() != null && request.getDescription().length() > 200) {
            throw invalidInput("description must be at most 200 characters");
        }
        var payment = new Payment(request.getToAccountId(), amount, request.getCurrency(),
                request.getConfirmationToken() != null && !request.getConfirmationToken().isBlank(), false);

        Admission admission = tx.execute(status -> admit(userId, id, request, payment, amount, run, idempotencyKey));
        switch (admission) {
            case Refused refused -> {
                recordRefusal(id, userId, refused.refusal().code(), request, amount, run);
                throw coded(refused.refusal());
            }
            case InFlight ignored -> throw inFlight();
            case Completed done -> {
                return new PaymentOutcome(transactions.convertToResponse(done.transaction()), done.replay());
            }
            case Admitted ignored -> { /* fall through to the transfer */ }
        }

        MandateRow mandate = get(userId, id);
        String description = request.getDescription() != null && !request.getDescription().isBlank()
                ? request.getDescription() : mandate.purpose();
        TransactionResponse response;
        try {
            response = transactions.transfer(new TransferRequest(mandate.terms().fromAccountId(), request.getToAccountId(),
                    amount.doubleValue(), description), userId, http);
        } catch (RuntimeException failure) {
            throw failAfterAdmission(userId, id, idempotencyKey, request, amount, run, failure);
        }
        try {
            settle(userId, id, idempotencyKey, request, amount, run, response);
        } catch (RuntimeException failure) {
            // The money has moved but the bookkeeping did not commit. The reservation is still in place (so the
            // allowance is not under-counted) and the same key settles it on retry.
            logger.error("Mandate {} payment {} moved money but could not be settled: {}", id, idempotencyKey,
                    failure.toString());
            throw new CodedProblemException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_IN_PROGRESS",
                    "The payment was executed but not yet recorded against the mandate; retry with the same Idempotency-Key", failure);
        }
        return new PaymentOutcome(response, false);
    }

    /** Admit step, inside one transaction holding the mandate row lock. */
    private Admission admit(long userId, UUID id, AgentPaymentRequest request, Payment payment, BigDecimal amount,
                            String run, String key) {
        Instant now = clock.instant();
        MandateRow mandate = mandates.lock(id, userId).orElseThrow(MandateService::notFound);
        boolean signatureValid = signer.verify(mandate.terms(), mandate.termsSignature());
        if (!signatureValid) {
            return new Refused(MandatePolicy.check(mandate, false, payment, now).orElseThrow());
        }

        Optional<PaymentRow> existing = mandates.payment(id, key);
        if (existing.isPresent()) {
            return resume(userId, mandate, existing.get(), payment, run, key, now);
        }

        boolean stepUpConfirmed = MandatePolicy.needsStepUp(mandate.terms(), amount) && payment.hasConfirmationToken()
                && signer.verifyConfirmation(request.getConfirmationToken(), id, userId, request.getToAccountId(),
                amount, run, now);
        Optional<Refusal> refusal = MandatePolicy.check(mandate, true,
                new Payment(payment.toAccountId(), amount, payment.currency(), payment.hasConfirmationToken(), stepUpConfirmed), now);
        if (refusal.isPresent()) {
            if (MandatePolicy.EXPIRED.equals(refusal.get().code())) expire(mandate, now);
            return new Refused(refusal.get());
        }

        BigDecimal usedAfter = mandate.usedAmount().add(amount);
        int countAfter = mandate.usedCount() + 1;
        mandates.addUsage(id, amount, MandatePolicy.reachesCap(mandate.terms(), usedAfter, countAfter)
                ? MandateRow.EXHAUSTED : MandateRow.ACTIVE, now);
        mandates.insertPayment(id, amount, request.getToAccountId(), run, key, now);
        return new Admitted();
    }

    /** The key was admitted before: replay it, settle it, wait for it, or take it over. */
    private Admission resume(long userId, MandateRow mandate, PaymentRow row, Payment payment, String run, String key,
                             Instant now) {
        UUID id = mandate.id();
        if (row.toAccountId() != payment.toAccountId() || row.amount().compareTo(payment.amount()) != 0
                || !row.agentRunId().equals(run)) {
            return new Refused(new Refusal(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "The Idempotency-Key was used for a different payment"));
        }
        if (row.transactionId() != null) {
            return transactionRepository.findById(row.transactionId())
                    .<Admission>map(found -> new Completed(found, true)).orElseGet(InFlight::new);
        }
        Optional<Transaction> moved = transactionRepository.findByUserIdAndIdempotencyKey(userId, key);
        if (moved.isPresent()) {
            Transaction found = moved.get();
            if (found.getType() != Transaction.TransactionType.TRANSFER
                    || !java.util.Objects.equals(found.getFromAccountId(), mandate.terms().fromAccountId())
                    || !java.util.Objects.equals(found.getToAccountId(), row.toAccountId())
                    || found.getAmount().compareTo(row.amount()) != 0) {
                release(mandate, row, now);
                return new Refused(new Refusal(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                        "The Idempotency-Key belongs to a different transaction"));
            }
            if (found.getStatus() == Transaction.TransactionStatus.PENDING) {
                return new InFlight();
            }
            mandates.completePayment(row.id(), found.getId());
            executedEvents(mandate, found.getId(), row.amount(), row.toAccountId(), found.getStatus().name(), run, now);
            return new Completed(found, false);
        }
        if (row.claimedAt().plus(CLAIM_TTL).isAfter(now)) {
            return new InFlight();
        }
        // An orphaned reservation: the attempt that made it died or was never answered, and no money moved.
        if (!now.isBefore(mandate.terms().validUntil())) {
            release(mandate, row, now);
            expire(mandate, now);
            return new Refused(new Refusal(HttpStatus.CONFLICT, MandatePolicy.EXPIRED, "The mandate has expired"));
        }
        if (MandateRow.REVOKED.equals(mandate.status())) {
            release(mandate, row, now);
            return new Refused(new Refusal(HttpStatus.CONFLICT, MandatePolicy.INACTIVE, "The mandate is REVOKED"));
        }
        mandates.claimPayment(row.id(), now);
        return new Admitted();
    }

    /** Gives a reservation back. The mandate row must be locked by this transaction. */
    private void release(MandateRow mandate, PaymentRow row, Instant now) {
        mandates.deletePayment(row.id());
        BigDecimal usedAfter = mandate.usedAmount().subtract(row.amount());
        int countAfter = mandate.usedCount() - 1;
        String status = mandate.status();
        if (MandateRow.EXHAUSTED.equals(status) && !MandatePolicy.reachesCap(mandate.terms(), usedAfter, countAfter)) {
            status = MandateRow.ACTIVE;
        }
        mandates.removeUsage(mandate.id(), row.amount(), status, now);
    }

    private void expire(MandateRow mandate, Instant now) {
        if (MandateRow.ACTIVE.equals(mandate.status())) {
            mandates.setStatus(mandate.id(), MandateRow.EXPIRED, now);
            mandates.event(mandate.id(), mandate.userId(), "MANDATE_EXPIRED",
                    Map.of("validUntil", mandate.terms().validUntil().toString()), null, now);
        }
    }

    /** Settle step: the transfer returned a record. */
    private void settle(long userId, UUID id, String key, AgentPaymentRequest request, BigDecimal amount, String run,
                        TransactionResponse response) {
        tx.executeWithoutResult(status -> {
            Instant now = clock.instant();
            MandateRow mandate = mandates.lock(id, userId).orElseThrow(MandateService::notFound);
            Optional<PaymentRow> row = mandates.payment(id, key);
            if (row.isPresent()) {
                // A concurrent retry may have settled it already (it saw the finished transaction first).
                if (row.get().transactionId() != null) return;
                mandates.completePayment(row.get().id(), response.getId());
            } else {
                // A retry took the reservation back while this attempt was still completing (a stalled attempt
                // outliving CLAIM_TTL). The money moved, so it must be counted if the caps still allow it.
                BigDecimal usedAfter = mandate.usedAmount().add(amount);
                int countAfter = mandate.usedCount() + 1;
                boolean fits = usedAfter.compareTo(mandate.terms().maxTotalAmount()) <= 0
                        && countAfter <= mandate.terms().maxUses();
                if (fits) {
                    mandates.addUsage(id, amount, MandatePolicy.reachesCap(mandate.terms(), usedAfter, countAfter)
                            ? MandateRow.EXHAUSTED : mandate.status(), now);
                } else {
                    logger.error("Mandate {} is over its caps by an unreserved payment (transaction {})", id, response.getId());
                }
                mandates.insertCompletedPayment(id, response.getId(), amount, request.getToAccountId(), run, key, now);
            }
            MandateRow current = mandates.find(id, userId).orElse(mandate);
            executedEvents(current, response.getId(), amount, request.getToAccountId(), String.valueOf(response.getStatus()), run, now);
        });
    }

    private void executedEvents(MandateRow mandate, long transactionId, BigDecimal amount, long toAccountId,
                                String transactionStatus, String run, Instant now) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("transactionId", transactionId);
        detail.put("toAccountId", toAccountId);
        detail.put("amount", MandateTerms.scale4(amount));
        detail.put("transactionStatus", transactionStatus);
        mandates.event(mandate.id(), mandate.userId(), "PAYMENT_EXECUTED", detail, run, now);
        if (MandateRow.EXHAUSTED.equals(mandate.status()) && !mandates.hasEvent(mandate.id(), "MANDATE_EXHAUSTED")) {
            mandates.event(mandate.id(), mandate.userId(), "MANDATE_EXHAUSTED",
                    Map.of("usedAmount", MandateTerms.scale4(mandate.usedAmount()), "usedCount", mandate.usedCount()), run, now);
        }
    }

    /**
     * The transfer threw. Release the reservation unless a transaction row exists for the key (outcome unknown:
     * the money may have moved or may still), then translate the failure for the caller.
     */
    private RuntimeException failAfterAdmission(long userId, UUID id, String key, AgentPaymentRequest request,
                                                BigDecimal amount, String run, RuntimeException failure) {
        boolean released = false;
        try {
            released = Boolean.TRUE.equals(tx.execute(status -> {
                MandateRow mandate = mandates.lock(id, userId).orElse(null);
                PaymentRow row = mandate == null ? null : mandates.payment(id, key).orElse(null);
                if (row == null || row.transactionId() != null) return false;
                if (transactionRepository.findByUserIdAndIdempotencyKey(userId, key).isPresent()) return false;
                release(mandate, row, clock.instant());
                return true;
            }));
        } catch (RuntimeException bookkeeping) {
            // The reservation stays: the allowance is over-counted until a retry with the key resolves it.
            logger.error("Mandate {} reservation for {} could not be released: {}", id, key, bookkeeping.toString());
            failure.addSuppressed(bookkeeping);
        }
        RuntimeException mapped = translate(failure);
        if (released) {
            String code = mapped instanceof CodedProblemException coded ? coded.code() : "TRANSFER_FAILED";
            recordRefusal(id, userId, code, request, amount, run);
        } else {
            logger.warn("Mandate {} payment {} failed with the outcome unknown; reservation kept ({})", id, key,
                    failure.getClass().getSimpleName());
        }
        return mapped;
    }

    /** Gives the existing transfer errors a stable code where they have none. */
    private static RuntimeException translate(RuntimeException failure) {
        if (failure instanceof CodedProblemException) return failure;
        if (failure instanceof InsufficientFundsException) {
            return new CodedProblemException(HttpStatus.BAD_REQUEST, "INSUFFICIENT_FUNDS", failure.getMessage(), failure);
        }
        if (failure instanceof ResponseStatusException status) {
            if (status.getStatusCode().value() == HttpStatus.SERVICE_UNAVAILABLE.value()) {
                return new CodedProblemException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_IN_PROGRESS",
                        status.getReason() == null ? "The payment outcome requires reconciliation" : status.getReason(), failure);
            }
            return failure;
        }
        if (failure.getMessage() != null && failure.getMessage().startsWith("Transaction rejected by fraud check")) {
            return new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FRAUD_REJECTED", failure.getMessage(), failure);
        }
        return failure;
    }

    /** Written in its own transaction so it outlives whatever rolled the payment back. */
    private void recordRefusal(UUID id, long userId, String code, AgentPaymentRequest request, BigDecimal amount, String run) {
        try {
            isolated.executeWithoutResult(status -> {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("code", code);
                detail.put("toAccountId", request.getToAccountId());
                detail.put("amount", MandateTerms.scale4(amount));
                detail.put("currency", request.getCurrency());
                mandates.event(id, userId, "PAYMENT_REFUSED", detail, run, clock.instant());
            });
        } catch (RuntimeException logFailure) {
            logger.error("Could not record the refusal {} for mandate {}: {}", code, id, logFailure.toString());
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private static BigDecimal amount(String text) {
        BigDecimal value = MandatePolicy.parseDecimal(text).orElseThrow(() -> invalidInput("amount must be a decimal string"));
        if (value.signum() <= 0) throw invalidInput("amount must be greater than 0");
        return value;
    }

    private static String agentRunId(String run) {
        if (run == null || run.isEmpty() || run.length() > 100) throw invalidInput("agentRunId must be 1 to 100 characters");
        return run;
    }

    private static CodedProblemException invalidInput(String detail) {
        return new CodedProblemException(HttpStatus.BAD_REQUEST, "INVALID_INPUT", detail);
    }

    private static CodedProblemException notFound() {
        return new CodedProblemException(HttpStatus.NOT_FOUND, MandatePolicy.NOT_FOUND, "Mandate not found");
    }

    private static CodedProblemException inFlight() {
        return new CodedProblemException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_IN_PROGRESS",
                "Another attempt with this Idempotency-Key is still running; retry shortly");
    }

    private static CodedProblemException coded(Refusal refusal) {
        return new CodedProblemException(refusal.status(), refusal.code(), refusal.detail());
    }
}
