package com.banking.transactionsservice.scheduled;

import com.banking.transactionsservice.client.AccountCurrencyClient;
import com.banking.transactionsservice.contract.model.ScheduledPaymentRequest;
import com.banking.transactionsservice.dto.PayeePayment;
import com.banking.transactionsservice.dto.TransactionResponse;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.limits.LimitService;
import com.banking.transactionsservice.limits.LimitsProperties;
import com.banking.transactionsservice.payees.PayeeService;
import com.banking.transactionsservice.scheduled.ScheduledPayment.Frequency;
import com.banking.transactionsservice.scheduled.ScheduledPayment.Outcome;
import com.banking.transactionsservice.scheduled.ScheduledPayment.Run;
import com.banking.transactionsservice.scheduled.ScheduledPayment.Status;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.TransactionService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Payments a customer sets up in advance, and the worker that makes them. A due payment runs through the ordinary
 * payee payment, so limits, the hold threshold and fraud screening apply on the day it is made.
 *
 * <p>A refusal (no funds, over a limit) settles that date as FAILED and the schedule carries on; it is not tried again
 * that day. Anything else leaves the outcome open: the date is retried under the same idempotency key until the
 * payment's own record says what happened, or until it is clear that none was made.
 */
@Service
public class ScheduledPaymentService {
    private static final Logger logger = LoggerFactory.getLogger(ScheduledPaymentService.class);
    /** Longer than one payment can take: every remote call it makes has a timeout of a few seconds. */
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final Duration RETRY = Duration.ofMinutes(1);
    private static final int MAX_ATTEMPTS = 10;
    private static final int BATCH = 50;
    private static final int MAX_DETAIL = 300;
    /** Client errors that do not mean the payment was refused. */
    private static final Set<Integer> OPEN_OUTCOME = Set.of(408, 409, 429);

    private final ScheduledPaymentStore store;
    private final PayeeService payees;
    private final TransactionService transactions;
    private final AccountCurrencyClient accounts;
    private final LimitService limits;
    private final LimitsProperties limitsProperties;
    private final Clock clock;
    private final boolean enabled;

    public ScheduledPaymentService(ScheduledPaymentStore store, PayeeService payees, TransactionService transactions,
                                   AccountCurrencyClient accounts, LimitService limits, LimitsProperties limitsProperties,
                                   Clock clock, @Value("${transactions.scheduled.enabled:true}") boolean enabled) {
        this.store = store;
        this.payees = payees;
        this.transactions = transactions;
        this.accounts = accounts;
        this.limits = limits;
        this.limitsProperties = limitsProperties;
        this.clock = clock;
        this.enabled = enabled;
    }

    public List<ScheduledPayment> list(long userId) {
        return store.list(userId);
    }

    public ScheduledPayment create(long userId, ScheduledPaymentRequest request, String idempotencyKey,
                                   HttpServletRequest http) {
        var amount = PayeeService.amount(request.getAmount());
        PayeePayment payment = payees.prepare(userId, request.getPayeeId(), request.getFromAccountId(), amount,
                request.getReference());
        Frequency frequency = Frequency.valueOf(request.getFrequency().name());
        LocalDate start = request.getStartDate();
        LocalDate end = request.getEndDate();
        LocalDate today = today();
        if (start.isBefore(today) || start.isAfter(today.plusYears(1))) {
            throw invalid("startDate", "Choose a date from today to a year from now");
        }
        if (end != null && (frequency == Frequency.ONCE || end.isBefore(start))) {
            throw invalid("endDate", frequency == Frequency.ONCE
                    ? "A one-off payment has no end date" : "The last payment can't be before the first");
        }
        var created = new ScheduledPayment(UUID.randomUUID(), userId, request.getFromAccountId(), request.getPayeeId(),
                payment.rail(), payment.payeeName(), payment.destination(), amount, payment.reference(), frequency, start,
                end, 0, start, Status.ACTIVE, 0, clock.instant(), null);
        var earlier = store.findByKey(userId, idempotencyKey);
        if (earlier.isPresent()) {
            return replay(earlier.get(), created);
        }
        accounts.requirePayable(request.getFromAccountId(), http);
        if (!"AUD".equals(accounts.currencyOf(request.getFromAccountId(), http))) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "PAYMENT_CURRENCY_UNSUPPORTED",
                    "Payments to BSB, PayID and BPAY payees are made from Australian dollar accounts");
        }
        limits.checkPerTransaction(userId, amount, "AUD");
        payment.receiver().get(); // an account at this bank must exist and be able to receive
        try {
            store.insert(created, idempotencyKey);
        } catch (DuplicateKeyException raced) {
            return replay(store.findByKey(userId, idempotencyKey).orElseThrow(() -> raced), created);
        }
        return created;
    }

    private static ScheduledPayment replay(ScheduledPayment existing, ScheduledPayment requested) {
        boolean same = existing.fromAccountId() == requested.fromAccountId()
                && existing.payeeId().equals(requested.payeeId())
                && existing.amount().compareTo(requested.amount()) == 0
                && java.util.Objects.equals(existing.reference(), requested.reference())
                && existing.frequency() == requested.frequency()
                && existing.startDate().equals(requested.startDate())
                && java.util.Objects.equals(existing.endDate(), requested.endDate());
        if (!same) {
            throw new CodedProblemException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency key was reused for a different scheduled payment");
        }
        return existing;
    }

    /** Stops every later payment. Cancelling twice is fine. */
    public void cancel(long userId, UUID id) {
        ScheduledPayment payment = store.find(userId, id).orElseThrow(() -> new CodedProblemException(
                HttpStatus.NOT_FOUND, "SCHEDULED_PAYMENT_NOT_FOUND", "Scheduled payment not found"));
        if (payment.status() == Status.CANCELLED || store.cancel(userId, id, clock.instant())) {
            return;
        }
        throw new CodedProblemException(HttpStatus.CONFLICT, "SCHEDULED_PAYMENT_NOT_ACTIVE",
                store.find(userId, id).filter(current -> current.status() == Status.ACTIVE).isPresent()
                        ? "This payment is being made right now. Try again in a moment"
                        : "This scheduled payment has already finished");
    }

    @Scheduled(initialDelayString = "${transactions.scheduled.delay-ms:15000}",
            fixedDelayString = "${transactions.scheduled.delay-ms:15000}")
    public void poll() {
        if (enabled) {
            payDue();
        }
    }

    /** Makes the payments that are due, at most one batch, and returns how many it dealt with. */
    public int payDue() {
        int handled = 0;
        while (handled < BATCH) {
            UUID token = UUID.randomUUID();
            Instant now = clock.instant();
            Optional<ScheduledPayment> due = store.claim(today(), now, now.plus(LEASE), token);
            if (due.isEmpty()) {
                break;
            }
            pay(due.get(), token);
            handled++;
        }
        return handled;
    }

    private void pay(ScheduledPayment due, UUID token) {
        try {
            settle(due, token, transactions.payScheduled(payees.prepare(due.userId(), due.payeeId(), due.fromAccountId(),
                    due.amount(), due.reference()), due.userId(), due.idempotencyKey()));
        } catch (ResponseStatusException refused) {
            int status = refused.getStatusCode().value();
            if (status >= 400 && status < 500 && !OPEN_OUTCOME.contains(status)) {
                fail(due, token, refused instanceof CodedProblemException coded ? coded.code() : "REFUSED",
                        refused.getReason());
            } else {
                unresolved(due, token, refused);
            }
        } catch (RuntimeException unknown) {
            unresolved(due, token, unknown);
        }
    }

    private void unresolved(ScheduledPayment due, UUID token, RuntimeException failure) {
        logger.warn("Scheduled payment {} for {} has no outcome yet, attempt {} ({})", due.id(), due.nextDate(),
                due.attempts(), failure.getClass().getSimpleName());
        var recorded = transactions.findByKey(due.userId(), due.idempotencyKey());
        if (recorded.isPresent() && recorded.get().getStatus() != TransactionStatus.PENDING) {
            settle(due, token, recorded.get());
        } else if (recorded.isEmpty() && due.attempts() >= MAX_ATTEMPTS) {
            fail(due, token, "PAYMENT_UNAVAILABLE", "We couldn't make this payment");
        } else {
            store.retryLater(due, token, clock.instant().plus(RETRY));
        }
    }

    private void settle(ScheduledPayment due, UUID token, TransactionResponse payment) {
        switch (payment.getStatus()) {
            case COMPLETED -> store.settle(due, token,
                    new Run(due.nextDate(), Outcome.PAID, payment.getId(), null, null), clock.instant());
            case HELD -> store.settle(due, token,
                    new Run(due.nextDate(), Outcome.UNDER_REVIEW, payment.getId(), null, null), clock.instant());
            case FAILED, CANCELLED -> fail(due, token, "PAYMENT_NOT_MADE", "We couldn't make this payment");
            case PENDING -> store.retryLater(due, token, clock.instant().plus(RETRY));
        }
    }

    private void fail(ScheduledPayment due, UUID token, String code, String detail) {
        if ("INSUFFICIENT_FUNDS".equals(code)) {
            detail = "There wasn't enough money in your account";
        }
        String text = detail == null || detail.isBlank() ? "We couldn't make this payment" : detail;
        store.settle(due, token, new Run(due.nextDate(), Outcome.FAILED, null, code,
                text.substring(0, Math.min(MAX_DETAIL, text.length()))), clock.instant());
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(ZoneId.of(limitsProperties.zone())));
    }

    private static CodedProblemException invalid(String field, String detail) {
        var problem = new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "SCHEDULE_INVALID", detail);
        problem.getBody().setProperty("field", field);
        return problem;
    }
}
