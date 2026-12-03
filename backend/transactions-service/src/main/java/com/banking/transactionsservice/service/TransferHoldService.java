package com.banking.transactionsservice.service;

import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.event.TransactionEventOutbox;
import com.banking.transactionsservice.fx.FxProperties;
import com.banking.transactionsservice.fx.FxQuoteService;
import com.banking.transactionsservice.repository.TransactionRepository;
import io.opentelemetry.api.metrics.DoubleHistogram;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

/**
 * HELD transactions: large transfers and withdrawals recorded without touching the ledger until an
 * operator releases them. Nothing is reserved while held, so a HELD row has no ledger or recovery
 * state.
 *
 * <p>Release claims the row atomically (HELD to PENDING with {@code movement_posting} set, which the
 * customer cancel query refuses to touch) and then runs the ordinary movement, which re-checks the
 * customer's limits at that moment. After a failed release the row is put back to HELD if and only
 * if no movement decision references it; otherwise the decision's own recovery owns the row.
 */
@Service
public class TransferHoldService {
    private static final Logger logger = LoggerFactory.getLogger(TransferHoldService.class);

    private final TransactionRepository transactions;
    private final MovementCoordinator coordinator;
    private final PaymentComplianceService compliance;
    private final TransactionEventOutbox outbox;
    private final JdbcTemplate jdbc;
    private final DoubleHistogram transferAmountHistogram;
    private final FxQuoteService fxQuotes;
    private final FxProperties fxProperties;
    private final TransactionTemplate transactionTemplate;

    public TransferHoldService(TransactionRepository transactions, MovementCoordinator coordinator,
                               PaymentComplianceService compliance, TransactionEventOutbox outbox,
                               JdbcTemplate jdbc, DoubleHistogram transferAmountHistogram,
                               FxQuoteService fxQuotes, FxProperties fxProperties,
                               PlatformTransactionManager transactionManager) {
        this.fxQuotes = fxQuotes;
        this.fxProperties = fxProperties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactions = transactions;
        this.coordinator = coordinator;
        this.compliance = compliance;
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.transferAmountHistogram = transferAmountHistogram;
    }

    /**
     * Records the transfer as HELD. A quoted FX transfer consumes its quote here, in the same transaction as
     * the row: quotes live seconds and a hold lasts until an operator acts, so the customer's rate is honoured
     * at release instead of being re-quoted (or refused as expired). A failed insert rolls the consumption back.
     */
    @Transactional
    public Transaction hold(Transaction draft) {
        if (draft.getFxQuoteId() != null) {
            try {
                fxQuotes.consume(draft.getFxQuoteId(), draft.getUserId());
            } catch (CodedProblemException used) {
                // The conditional UPDATE waited on a concurrent request's row lock, so a request with our
                // Idempotency-Key has committed by now: replay it. Otherwise the quote was used by another request.
                if (FxQuoteService.ALREADY_USED.equals(used.code()) && draft.getIdempotencyKey() != null) {
                    var existing = transactions.findByUserIdAndIdempotencyKey(draft.getUserId(),
                            draft.getIdempotencyKey());
                    if (existing.isPresent()) {
                        throw new IdempotentReplayException(existing.get());
                    }
                }
                throw used;
            }
        }
        draft.setStatus(TransactionStatus.HELD);
        Transaction saved = transactions.saveAndFlush(draft);
        outbox.enqueue(saved);
        return saved;
    }

    /** Not transactional: the movement runs its own durable transactions. */
    public Transaction release(long id, long adminId) {
        Transaction held = require(id);
        if (held.getStatus() == TransactionStatus.HELD && held.getFxQuoteId() != null && rateTooOld(held)) {
            expireHeldRate(held, adminId);
        }
        if (held.getStatus() != TransactionStatus.HELD
                || transactions.claimHeld(id, adminId, TransactionStatus.HELD, TransactionStatus.PENDING) != 1) {
            throw notHeld();
        }
        Transaction settled;
        try {
            // A held FX transfer consumed its quote when it was held; release honours the recorded rate.
            Transaction row = require(id);
            settled = coordinator.execute(row, row.getFxQuoteId() != null);
        } catch (RuntimeException failure) {
            if (!referencedByDecision(id)) {
                transactions.revertClaim(id, TransactionStatus.HELD, TransactionStatus.PENDING);
            }
            throw failure;
        }
        transferAmountHistogram.record(settled.getAmount().doubleValue());
        compliance.fanOutPaymentAndCompliance(settled.getId(), settled.getType().name(), settled.getAmount().doubleValue());
        logger.info("Held transaction {} released by {}", id, adminId);
        return settled;
    }

    /** The locked rate is measured from when the hold was recorded, which is when its quote was consumed. */
    private boolean rateTooOld(Transaction held) {
        LocalDateTime lockedAt = held.getCreatedAt();
        return lockedAt != null && lockedAt.plus(fxProperties.heldRateMaxAge()).isBefore(LocalDateTime.now());
    }

    /**
     * A held FX transfer is a free option on the rate if it can be released any time later. Past
     * {@code transactions.fx.held-rate-max-age} the hold is cancelled (a CANCELLED event is published) and the
     * release fails; the customer has to transfer again at a fresh rate. Nothing moved, so there is nothing to
     * reverse.
     */
    private void expireHeldRate(Transaction held, long adminId) {
        Boolean cancelled = transactionTemplate.execute(status -> {
            if (transactions.rejectHeld(held.getId(), adminId, TransactionStatus.HELD, TransactionStatus.CANCELLED,
                    LocalDateTime.now()) != 1) {
                return false;
            }
            outbox.enqueue(require(held.getId()));
            return true;
        });
        if (Boolean.TRUE.equals(cancelled)) {
            logger.info("Held FX transaction {} cancelled: locked rate older than {}", held.getId(),
                    fxProperties.heldRateMaxAge());
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_HELD_RATE_EXPIRED",
                    "The locked exchange rate is older than " + fxProperties.heldRateMaxAge()
                            + "; the held transfer was cancelled. Submit a new transfer with a new quote.");
        }
        throw notHeld();
    }

    @Transactional
    public Transaction reject(long id, long adminId) {
        require(id);
        if (transactions.rejectHeld(id, adminId, TransactionStatus.HELD, TransactionStatus.CANCELLED,
                LocalDateTime.now()) != 1) {
            throw notHeld();
        }
        Transaction rejected = require(id);
        outbox.enqueue(rejected);
        logger.info("Held transaction {} rejected by {}", id, adminId);
        return rejected;
    }

    /** A decision row with this ledger id exists only once the reservation transaction committed. */
    private boolean referencedByDecision(long id) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM transactions_service.movement_decisions WHERE ledger_id = ?", Integer.class, id);
        return count != null && count > 0;
    }

    private Transaction require(long id) {
        return transactions.findById(id)
                .orElseThrow(() -> new CodedProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Transaction not found"));
    }

    private static CodedProblemException notHeld() {
        return new CodedProblemException(HttpStatus.CONFLICT, "NOT_HELD", "Transaction is not in HELD state");
    }
}
