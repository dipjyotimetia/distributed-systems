package com.banking.transactionsservice.service;

import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.contract.model.MovementIntent;
import com.banking.transactionsservice.contract.model.MovementOutcome;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.event.TransactionEventOutbox;
import com.banking.transactionsservice.limits.LimitBusyException;
import com.banking.transactionsservice.limits.LimitExceededException;
import com.banking.transactionsservice.limits.LimitService;
import com.banking.transactionsservice.service.MovementCoordinator.Action;
import com.banking.transactionsservice.service.MovementCoordinator.Movement;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.concurrent.atomic.AtomicReference;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class CustomerMovements {
    /**
     * REVIEW_REQUIRED: the worker gave up (too many attempts, too old, or a ledger refusal while a reservation
     * may be held) and waits for an operator. COMPENSATE: an operator asked the worker to release the ledger
     * reservation and the limit charge, then reject the movement. Both report PENDING to the customer.
     */
    private enum Stage { SCREENING, RESERVE, POST, POSTED, REJECTED, REVIEW_REQUIRED, COMPENSATE }

    private static final Logger logger = LoggerFactory.getLogger(CustomerMovements.class);
    private static final int ERROR_MAX_LEN = 1000;
    /** ABORTED descriptions from the accounts ledger that a retry will get again (accounts MovementReservations). */
    private static final Set<String> FINAL_ABORTS = Set.of("Account is not active",
            "Movement does not match reservation", "Movement already resolved",
            "Destination balance exceeds the supported range");

    private record Intent(MovementIntent.TypeEnum type, Long from, Long to, String currency,
                          BigDecimal amount, String description) {}

    private record Entry(UUID id, long userId, Intent intent, Stage stage, String reason,
                         OffsetDateTime created, OffsetDateTime updated, int attempts) {
        MovementOutcome outcome() {
            var status = switch (stage) {
                // REVIEW_REQUIRED and COMPENSATE are still unresolved for the customer.
                case POSTED -> MovementOutcome.StatusEnum.POSTED;
                case REJECTED -> MovementOutcome.StatusEnum.REJECTED;
                default -> MovementOutcome.StatusEnum.PENDING;
            };
            return new MovementOutcome(id, status, created, updated).reasonCode(reason);
        }
    }

    private static final RowMapper<Entry> ENTRY = (row, index) -> new Entry(
            row.getObject("id", UUID.class), row.getLong("user_id"),
            new Intent(MovementIntent.TypeEnum.valueOf(row.getString("type")),
                    row.getObject("from_account_id", Long.class), row.getObject("to_account_id", Long.class),
                    row.getString("currency"), row.getBigDecimal("amount"), row.getString("description")),
            Stage.valueOf(row.getString("stage")), row.getString("reason_code"),
            row.getObject("created_at", OffsetDateTime.class), row.getObject("updated_at", OffsetDateTime.class),
            row.getInt("attempts"));

    @Value("${transactions.movements.worker-enabled:true}")
    private boolean workerEnabled;

    /** Unresolved or failed worker attempts in one stage before the movement waits for an operator. */
    @Value("${transactions.movements.max-attempts:20}")
    private int maxAttempts = 20;

    /** A movement still unresolved this long after acceptance waits for an operator after its next failure. */
    @Value("${fraud.transfer-merchant-category:" + TransactionService.DEFAULT_TRANSFER_MERCHANT_CATEGORY + "}")
    private String transferMerchantCategory = TransactionService.DEFAULT_TRANSFER_MERCHANT_CATEGORY;

    @Value("${transactions.movements.max-age:24h}")
    private Duration maxAge = Duration.ofHours(24);

    @Value("${transactions.movements.retry-initial-seconds:15}")
    private long retryInitialSeconds = 15;

    @Value("${transactions.movements.retry-max-seconds:900}")
    private long retryMaxSeconds = 900;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final AccountsServiceClient accounts;
    private final FraudServiceClient fraud;
    private final PaymentComplianceService compliance;
    private final TransactionEventOutbox outbox;
    private final LimitService limits;
    // Jackson 2 for outbox JSON; Boot auto-configures tools.jackson (Jackson 3) as the ObjectMapper bean.
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<Double> oldestPendingSeconds = new AtomicReference<>(0.0);
    private final AtomicReference<Double> reviewRequiredCount = new AtomicReference<>(0.0);
    private final Timer postingLatency;
    private final Counter screeningOutages;
    private final Counter reviewRequired;
    private final Counter workerFailures;

    public CustomerMovements(JdbcTemplate jdbc, PlatformTransactionManager manager, AccountsServiceClient accounts,
                             FraudServiceClient fraud, PaymentComplianceService compliance,
                             TransactionEventOutbox outbox, LimitService limits, MeterRegistry metrics) {
        this.limits = limits;
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(manager);
        this.accounts = accounts;
        this.fraud = fraud;
        this.compliance = compliance;
        this.outbox = outbox;
        postingLatency = metrics.timer("transactions.movements.accepted.to.posted");
        screeningOutages = metrics.counter("transactions.movements.screening.outages");
        reviewRequired = metrics.counter("transactions.movements.review.required.total");
        workerFailures = metrics.counter("transactions.movements.worker.failures");
        Gauge.builder("transactions.movements.review.required", reviewRequiredCount, AtomicReference::get)
                .register(metrics);
        Gauge.builder("transactions.movements.oldest.pending.seconds", oldestPendingSeconds, AtomicReference::get)
                .register(metrics);
    }

    @Transactional
    public MovementOutcome submit(long userId, String key, MovementIntent body) {
        if (key == null || !key.matches("[!-~]{1,128}")) throw invalid();
        Intent intent = normalize(body);
        int inserted = jdbc.update("""
                INSERT INTO transactions_service.customer_movements
                    (id, user_id, idempotency_key, type, from_account_id, to_account_id, currency, amount, description)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (user_id, idempotency_key) DO NOTHING
                """, UUID.randomUUID(), userId, key, intent.type().name(), intent.from(), intent.to(),
                intent.currency(), intent.amount(), intent.description());
        Entry entry = jdbc.queryForObject("""
                SELECT * FROM transactions_service.customer_movements WHERE user_id = ? AND idempotency_key = ?
                """, ENTRY, userId, key);
        if (!intent.equals(entry.intent())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED");
        }
        if (inserted == 1) {
            if (intent.from() != null && limits.enabled()) {
                // Refuse up front, rolling back the insert above, so a hopeless movement is not accepted
                // only to be rejected later. Retries of an existing key skip this and see their outcome.
                limits.checkPerTransaction(userId, intent.amount(), intent.currency());
                if (limits.requiresHold(userId, intent.amount(), intent.currency())) {
                    // This path has no operator step, so it cannot hold. The legacy transfer and
                    // withdraw endpoints do.
                    throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "REVIEW_REQUIRED_UNSUPPORTED",
                            "Movements at this size need operator review, which this endpoint does not support yet");
                }
            }
            enqueueLifecycle(entry, "PENDING", entry.created());
        }
        return entry.outcome();
    }

    public MovementOutcome get(long userId, UUID id) {
        return jdbc.query("SELECT * FROM transactions_service.customer_movements WHERE id = ? AND user_id = ?",
                        ENTRY, id, userId).stream().findFirst().map(Entry::outcome)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "NOT_FOUND"));
    }

    @Scheduled(fixedDelayString = "${transactions.movements.delay-ms:500}")
    public void recoverScheduled() {
        if (!workerEnabled) return;
        recover();
        oldestPendingSeconds.set(jdbc.queryForObject("""
                SELECT COALESCE(EXTRACT(EPOCH FROM (clock_timestamp() - MIN(created_at))), 0)
                FROM transactions_service.customer_movements WHERE stage IN ('SCREENING', 'RESERVE', 'POST')
                """, Double.class));
        reviewRequiredCount.set(jdbc.queryForObject("""
                SELECT CAST(count(*) AS DOUBLE PRECISION)
                FROM transactions_service.customer_movements WHERE stage = 'REVIEW_REQUIRED'
                """, Double.class));
    }

    public void recover() {
        for (int i = 0; i < 20; i++) {
            AtomicReference<Entry> claimed = new AtomicReference<>();
            try {
                if (!Boolean.TRUE.equals(transaction.execute(ignored -> processNext(claimed)))) return;
            } catch (RuntimeException failure) {
                if (claimed.get() == null) {
                    // Nothing was claimed (the selection itself failed): try again on the next pass.
                    logger.warn("Movement worker could not claim work: {}", failure.toString());
                    return;
                }
                // The claim transaction rolled back, so the movement is unchanged and due again at once. Push its
                // next attempt out in a transaction of its own, otherwise it would block the worker every pass.
                workerFailures.increment();
                logger.error("Movement {} failed in stage {}", claimed.get().id(), claimed.get().stage(), failure);
                try {
                    transaction.executeWithoutResult(ignored -> recordUnexpected(claimed.get(), failure));
                } catch (RuntimeException unrecorded) {
                    logger.error("Movement {} failure could not be recorded: {}", claimed.get().id(),
                            unrecorded.toString());
                    return;
                }
            }
        }
    }

    private boolean processNext(AtomicReference<Entry> claimed) {
        var ready = jdbc.query("""
                SELECT * FROM transactions_service.customer_movements
                WHERE stage IN ('SCREENING', 'RESERVE', 'POST', 'COMPENSATE') AND next_attempt <= clock_timestamp()
                ORDER BY next_attempt, id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, ENTRY);
        if (ready.isEmpty()) return false;
        Entry entry = ready.getFirst();
        claimed.set(entry);
        switch (entry.stage()) {
            case SCREENING -> screen(entry);
            case RESERVE -> reserve(entry);
            case POST -> post(entry);
            case COMPENSATE -> compensate(entry);
            default -> throw new IllegalStateException("Unexpected movement stage");
        }
        return true;
    }

    /**
     * A non-gRPC failure rolled the worker transaction back. Count it as an attempt and back off, or hand the
     * movement to an operator once it has failed too often or is too old. Runs in its own transaction; the row
     * is locked again and only touched if it is still in the stage that failed.
     */
    private void recordUnexpected(Entry entry, RuntimeException failure) {
        var current = jdbc.query("""
                SELECT * FROM transactions_service.customer_movements WHERE id = ? AND stage = ? FOR UPDATE SKIP LOCKED
                """, ENTRY, entry.id(), entry.stage().name());
        if (current.isEmpty()) return;
        retry(current.getFirst(), entry.stage(), "WORKER_ERROR", failure.toString());
    }

    private void screen(Entry entry) {
        Intent intent = entry.intent();
        Long account = intent.from() != null ? intent.from() : intent.to();
        var decision = fraud.checkTransaction(account.toString(), Long.toString(entry.userId()),
                intent.amount().doubleValue(), intent.type().name(),
                TransactionService.merchantCategory(intent.type().name(), transferMerchantCategory));
        if (decision.getReason().startsWith("fraud-service unavailable")
                || "external-verification-unavailable".equals(decision.getReason())) {
            screeningOutages.increment();
            transition(entry, Stage.SCREENING, "SCREENING_UNAVAILABLE", "FRAUD_UNAVAILABLE", 30);
            return;
        }
        if (!decision.getApproved()) {
            transition(entry, Stage.REJECTED, "SCREENING_REJECTED", "FRAUD_REJECTED", 0);
            return;
        }
        try {
            if (intent.type() == MovementIntent.TypeEnum.TRANSFER) {
                compliance.verifyTransferCompliance(intent.from(), intent.to());
            }
        } catch (RuntimeException unavailable) {
            screeningOutages.increment();
            transition(entry, Stage.SCREENING, "SCREENING_UNAVAILABLE", "COMPLIANCE_UNRESOLVED", 30);
            return;
        }
        transition(entry, Stage.RESERVE, null, "APPROVED", 0);
    }

    private void reserve(Entry entry) {
        Intent intent = entry.intent();
        String reference = entry.id().toString();
        if (intent.from() != null && limits.enabled() && !limits.isCharged(reference)) {
            // The limit is charged in a worker transaction of its own, and committed, before the first
            // ledger call. A retry therefore never re-evaluates the limits for a movement whose
            // reservation may already exist (which could reject it without releasing that hold): once
            // charged, every later pass goes straight to the ledger. Rejecting here is safe because
            // nothing has been reserved yet.
            try {
                limits.charge(entry.userId(), intent.amount(), intent.currency(), reference);
            } catch (LimitExceededException limit) {
                transition(entry, Stage.REJECTED, limit.reasonCode(), null, 0);
            } catch (LimitBusyException busy) {
                transition(entry, Stage.RESERVE, "LIMIT_BUSY", null, 2);
            }
            return; // still RESERVE and due: the next worker pass reserves
        }
        try {
            apply(entry, Action.RESERVE);
        } catch (StatusRuntimeException failure) {
            String description = failure.getStatus().getDescription();
            String rejection = switch (failure.getStatus().getCode()) {
                case NOT_FOUND -> "ACCOUNT_NOT_FOUND";
                case ABORTED -> "Account is not active".equals(description) ? "ACCOUNT_INACTIVE"
                        : FINAL_ABORTS.contains(description) ? "LEDGER_REFUSED" : null;
                case FAILED_PRECONDITION -> "CURRENCY_MISMATCH".equals(description)
                        || "CREDIT_CARD_PURCHASES_ONLY".equals(description)
                        ? description : "INSUFFICIENT_AVAILABLE_FUNDS";
                // A bad signature or an invalid command is refused the same way on every retry.
                case PERMISSION_DENIED, INVALID_ARGUMENT -> "LEDGER_REFUSED";
                default -> null;
            };
            if (rejection != null) {
                // Definite refusal: nothing is held, so give the limit charge back.
                limits.release(reference);
                transition(entry, Stage.REJECTED, rejection, null, 0);
            } else {
                retry(entry, Stage.RESERVE, "LEDGER_UNRESOLVED", describe(failure));
            }
            return;
        }
        transition(entry, Stage.POST, null, null, 0);
    }

    private void post(Entry entry) {
        try {
            apply(entry, Action.COMMIT);
        } catch (StatusRuntimeException failure) {
            if (finalRefusal(failure)) {
                // The reservation may still be held, so the movement cannot simply be rejected: an operator
                // decides whether to compensate it (docs/money-movement-recovery.md).
                escalate(entry, "LEDGER_REFUSED", entry.attempts() + 1, describe(failure));
            } else {
                retry(entry, Stage.POST, "LEDGER_UNRESOLVED", describe(failure));
            }
            return;
        }
        Intent intent = entry.intent();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO transactions_service.transactions
                    (user_id, from_account_id, to_account_id, amount, type, description, status, processed_at,
                     movement_posting, movement_id, category, category_source, source_currency)
                VALUES (?, ?, ?, ?, ?, ?, 'COMPLETED', ?, TRUE, ?, ?, 'SYSTEM', ?)
                ON CONFLICT (movement_id) DO NOTHING
                """, entry.userId(), intent.from(), intent.to(), intent.amount(), intent.type().name(),
                intent.description(), now.toLocalDateTime(), entry.id(),
                TransactionClassifier.fromMerchantOrType(
                        Transaction.TransactionType.valueOf(intent.type().name()), null).name(),
                intent.currency());
        Long ledgerId = jdbc.queryForObject("""
                SELECT id FROM transactions_service.transactions WHERE movement_id = ?
                """, Long.class, entry.id());
        Integer queued = jdbc.queryForObject("""
                SELECT count(*) FROM transactions_service.event_outbox WHERE transaction_id = ?
                """, Integer.class, ledgerId);
        if (queued == null || queued == 0) {
            Transaction legacy = new Transaction(entry.userId(), intent.from(), intent.to(), intent.amount(),
                    Transaction.TransactionType.valueOf(intent.type().name()), intent.description());
            legacy.setId(ledgerId);
            legacy.setSourceCurrency(intent.currency());
            legacy.setStatus(Transaction.TransactionStatus.COMPLETED);
            legacy.setProcessedAt(now.toLocalDateTime());
            outbox.enqueue(legacy);
        }

        enqueueLifecycle(entry, "POSTED", now);
        jdbc.update("""
                UPDATE transactions_service.customer_movements SET stage = 'POSTED', reason_code = NULL, updated_at = ?
                WHERE id = ?
                """, now, entry.id());
        postingLatency.record(Duration.between(entry.created(), now));
    }

    /**
     * Operator-requested compensation of a movement in REVIEW_REQUIRED: release whatever the ledger holds for
     * it (a release without a reservation also blocks a late reserve), give the limit charge back and reject.
     */
    private void compensate(Entry entry) {
        try {
            apply(entry, Action.COMPENSATE);
        } catch (StatusRuntimeException failure) {
            if (finalRefusal(failure) || failure.getStatus().getCode() == io.grpc.Status.Code.FAILED_PRECONDITION
                    || failure.getStatus().getCode() == io.grpc.Status.Code.NOT_FOUND) {
                // For example "Movement already resolved": the ledger has posted it. Back to the operator.
                escalate(entry, "COMPENSATE_REFUSED", entry.attempts() + 1, describe(failure));
            } else {
                retry(entry, Stage.COMPENSATE, "LEDGER_UNRESOLVED", describe(failure));
            }
            return;
        }
        limits.release(entry.id().toString());
        transition(entry, Stage.REJECTED, "OPERATOR_COMPENSATED", null, 0);
    }

    /** A ledger answer that a retry of the same command will get again. */
    private static boolean finalRefusal(StatusRuntimeException failure) {
        return switch (failure.getStatus().getCode()) {
            case PERMISSION_DENIED, INVALID_ARGUMENT -> true;
            case ABORTED -> FINAL_ABORTS.contains(failure.getStatus().getDescription())
                    || "Movement reservation missing".equals(failure.getStatus().getDescription())
                    || "Posted balance is outside the supported range".equals(failure.getStatus().getDescription());
            default -> false;
        };
    }

    /**
     * Same stage again after an unresolved or failed attempt, with exponential backoff. After
     * {@code max-attempts} attempts, or once the movement is older than {@code max-age}, it stops retrying
     * and waits for an operator instead.
     */
    private void retry(Entry entry, Stage stage, String reason, String error) {
        int attempts = entry.attempts() + 1;
        if (attempts >= Math.max(1, maxAttempts)
                || Duration.between(entry.created(), OffsetDateTime.now(ZoneOffset.UTC)).compareTo(maxAge) > 0) {
            escalate(entry, reason, attempts, error);
            return;
        }
        jdbc.update("""
                UPDATE transactions_service.customer_movements
                SET stage = ?, reason_code = ?, attempts = ?, last_error = ?, updated_at = clock_timestamp(),
                    next_attempt = clock_timestamp() + ? * interval '1 second'
                WHERE id = ?
                """, stage.name(), reason, attempts, truncate(error), retrySeconds(attempts), entry.id());
    }

    long retrySeconds(int attempts) {
        int shift = Math.min(Math.max(attempts, 1) - 1, 30);
        long delay = Math.max(1, retryInitialSeconds) << shift;
        return delay <= 0 || delay > retryMaxSeconds ? Math.max(1, retryMaxSeconds) : delay;
    }

    private void escalate(Entry entry, String reason, int attempts, String error) {
        jdbc.update("""
                UPDATE transactions_service.customer_movements
                SET stage = 'REVIEW_REQUIRED', reason_code = ?, attempts = ?, last_error = ?,
                    updated_at = clock_timestamp()
                WHERE id = ?
                """, reason, attempts, truncate(error), entry.id());
        reviewRequired.increment();
        logger.error("Movement {} needs operator review after {} attempt(s) in {}: {} ({})", entry.id(), attempts,
                entry.stage(), reason, error);
    }

    private static String describe(StatusRuntimeException failure) {
        String description = failure.getStatus().getDescription();
        return failure.getStatus().getCode() + (description == null ? "" : ": " + description);
    }

    private static String truncate(String value) {
        return value == null || value.length() <= ERROR_MAX_LEN ? value : value.substring(0, ERROR_MAX_LEN);
    }

    private void enqueueLifecycle(Entry entry, String status, OffsetDateTime at) {
        Intent intent = entry.intent();
        UUID eventId = UUID.nameUUIDFromBytes((entry.id() + ":" + status).getBytes(StandardCharsets.UTF_8));
        int scale = Currency.getInstance(intent.currency()).getDefaultFractionDigits();
        ObjectNode money = json.createObjectNode()
                .put("currency", intent.currency())
                .put("amount", intent.amount().setScale(scale).toPlainString());
        ObjectNode event = json.createObjectNode()
                .put("schemaVersion", 1)
                .put("eventId", eventId.toString())
                .put("movementId", entry.id().toString())
                .put("type", intent.type().name())
                .put("status", status)
                .put("occurredAt", at.toInstant().toString())
                .set("money", money);
        if (intent.from() != null) {
            event.put("fromAccountId", intent.from());
        }
        if (intent.to() != null) {
            event.put("toAccountId", intent.to());
        }
        try {
            outbox.enqueueMovement(entry.id(), eventId.toString(), json.writeValueAsString(event));
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Unable to serialize movement lifecycle event", failure);
        }
    }

    private void apply(Entry entry, Action action) {
        Intent intent = entry.intent();
        accounts.applyExact(entry.id(), action,
                new Movement(entry.userId(), intent.from(), intent.to(), intent.amount()), intent.currency());
    }

    private void transition(Entry entry, Stage stage, String reason, String screening, int retrySeconds) {
        jdbc.update("""
                UPDATE transactions_service.customer_movements
                SET stage = ?, reason_code = ?, screening_decision = COALESCE(?, screening_decision),
                    attempts = 0, last_error = NULL,
                    updated_at = clock_timestamp(), next_attempt = clock_timestamp() + ? * interval '1 second'
                WHERE id = ?
                """, stage.name(), reason, screening, retrySeconds, entry.id());
        if (screening != null) {
            jdbc.update("""
                    INSERT INTO transactions_service.movement_screening_audit AS audit (movement_id, decision, policy)
                    VALUES (?, ?, 'REQUIRE_SCREENING')
                    ON CONFLICT (movement_id, decision) DO UPDATE
                    SET attempts = audit.attempts + 1, last_seen = clock_timestamp()
                    """, entry.id(), screening);
        }
        if (stage == Stage.REJECTED) {
            enqueueLifecycle(entry, "REJECTED", OffsetDateTime.now(ZoneOffset.UTC));
        }
    }

    private static Intent normalize(MovementIntent input) {
        if (input == null || input.getType() == null || input.getMoney() == null) throw invalid();
        Long from = input.getFromAccountId();
        Long to = input.getToAccountId();
        boolean accountsValid = switch (input.getType()) {
            case DEPOSIT -> from == null && positive(to);
            case WITHDRAWAL -> positive(from) && to == null;
            case TRANSFER -> positive(from) && positive(to) && !Objects.equals(from, to);
        };
        String raw = input.getMoney().getAmount();
        String currency = input.getMoney().getCurrency();
        String description = input.getDescription();
        if (!accountsValid || currency == null || !currency.matches("[A-Z]{3}")
                || raw == null || raw.length() > 20 || !raw.matches("(0|[1-9][0-9]*)([.][0-9]+)?")
                || (description != null && description.length() > 255)) throw invalid();
        BigDecimal amount = new BigDecimal(raw);
        int currencyScale;
        try {
            currencyScale = Currency.getInstance(currency).getDefaultFractionDigits();
        } catch (IllegalArgumentException unknown) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "CURRENCY_MISMATCH");
        }
        if (currencyScale < 0 || currencyScale > 2 || amount.scale() > currencyScale
                || amount.signum() <= 0 || amount.setScale(2, RoundingMode.UNNECESSARY).precision() > 19) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_INPUT");
        }
        return new Intent(input.getType(), from, to, currency, amount.setScale(2, RoundingMode.UNNECESSARY), description);
    }

    private static boolean positive(Long account) {
        return account != null && account > 0;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_INPUT");
    }
}
