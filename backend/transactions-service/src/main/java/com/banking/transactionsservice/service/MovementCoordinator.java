package com.banking.transactionsservice.service;

import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.event.TransactionEventOutbox;
import com.banking.transactionsservice.fx.FxQuoteService;
import com.banking.transactionsservice.limits.LimitService;
import com.banking.transactionsservice.repository.TransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.UUID;

@Service
public class MovementCoordinator {
    private static final Logger logger = LoggerFactory.getLogger(MovementCoordinator.class);
    /**
     * {@code toUserId} is the destination's owner when that is another customer. The narratives are the statement
     * text of each account; the ledger keeps them from RESERVE, so they are not part of the stored decision.
     */
    public record Movement(long userId, Long fromAccountId, Long toAccountId, BigDecimal amount, Long toUserId,
                           String fromNarrative, String toNarrative) {
        public Movement(long userId, Long fromAccountId, Long toAccountId, BigDecimal amount) {
            this(userId, fromAccountId, toAccountId, amount, null, null, null);
        }
    }
    /**
     * The credit leg of a cross-currency movement: {@link Movement#amount()} leaves the source account in
     * {@code debitCurrency}; {@code creditAmount} (scale 2) arrives in {@code creditCurrency} at the quoted rate.
     */
    public record Fx(String debitCurrency, BigDecimal creditAmount, String creditCurrency, BigDecimal rate,
                     UUID quoteId) {}
    public enum Action { RESERVE, COMMIT, COMPENSATE }
    private record Decision(UUID operation, Movement movement, Fx fx, String state, boolean finalized, Long ledgerId) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate durable;
    private final AccountsServiceClient accounts;
    private final TransactionRepository ledger;
    private final TransactionEventOutbox outbox;
    private final LimitService limits;
    private final FxQuoteService fxQuotes;

    public MovementCoordinator(JdbcTemplate jdbc, PlatformTransactionManager manager, AccountsServiceClient accounts,
                               TransactionRepository ledger, TransactionEventOutbox outbox,
                               LimitService limits, FxQuoteService fxQuotes) {
        this.limits = limits;
        this.fxQuotes = fxQuotes;
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.ledger = ledger;
        this.outbox = outbox;
        durable = new TransactionTemplate(manager);
        durable.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Transaction execute(Transaction transaction) {
        return execute(transaction, false);
    }

    /**
     * @param quoteAlreadyConsumed true when the transaction's FX quote was consumed when the transfer was
     *        accepted (a HELD transfer being released), so the recorded rate is honoured and the expired lock is
     *        not consumed again
     */
    public Transaction execute(Transaction transaction, boolean quoteAlreadyConsumed) {
        if (java.util.Objects.equals(transaction.getFromAccountId(), transaction.getToAccountId())) {
            throw new IllegalArgumentException("Movement requires distinct accounts");
        }
        BigDecimal amount = transaction.getAmount().setScale(2, RoundingMode.UNNECESSARY);
        if (amount.signum() <= 0 || amount.precision() > 19) {
            throw new IllegalArgumentException("Invalid movement amount");
        }
        boolean toCustomer = transaction.getPayeeAccountId() != null;
        Movement movement = new Movement(transaction.getUserId(), transaction.getFromAccountId(),
                toCustomer ? transaction.getPayeeAccountId() : transaction.getToAccountId(), amount,
                toCustomer ? transaction.getPayeeUserId() : null,
                Narratives.from(transaction), Narratives.to(transaction));
        Fx fx = fxLeg(transaction);
        reconcile(movement);
        UUID operation = UUID.randomUUID();
        durable.executeWithoutResult(status -> jdbc.update("""
                INSERT INTO transactions_service.movement_decisions
                    (operation_id, user_id, from_account_id, to_account_id, amount, state,
                     fx_quote_id, fx_rate, fx_debit_currency, fx_credit_amount, fx_credit_currency, to_user_id)
                VALUES (?, ?, ?, ?, ?, 'STARTED', ?, ?, ?, ?, ?, ?)
                """, operation, movement.userId(), movement.fromAccountId(), movement.toAccountId(), amount,
                fx == null ? null : fx.quoteId(), fx == null ? null : fx.rate(),
                fx == null ? null : fx.debitCurrency(), fx == null ? null : fx.creditAmount(),
                fx == null ? null : fx.creditCurrency(), movement.toUserId()));
        Transaction saved;
        CodedProblemException[] refusal = new CodedProblemException[1];
        Transaction[] replay = new Transaction[1];
        try {
            saved = durable.execute(status -> {
                Decision decision = lock(operation);
                if (!"STARTED".equals(decision.state())) {
                    throw new IllegalStateException("Movement already resolved");
                }
                // Outbound limits are checked under a per-customer row lock that is held until this
                // transaction ends, and usage is recorded in the same transaction as the ledger row.
                // A rejection or rollback therefore leaves no usage behind.
                boolean outbound = movement.fromAccountId() != null;
                String currency = transaction.limitCurrency();
                try {
                    if (outbound) limits.authorize(movement.userId(), amount, currency);
                    if (transaction.getFxQuoteId() != null && !quoteAlreadyConsumed) {
                        fxQuotes.consume(transaction.getFxQuoteId(), movement.userId());
                    }
                } catch (CodedProblemException rejected) {
                    // A used quote may be our own retry's doing: a concurrent request with the same
                    // Idempotency-Key waited on the customer lock, recorded its transaction and consumed the
                    // quote. The lock wait is over, so this lookup now sees that row. If there is none, the
                    // quote really was used by something else and the refusal stands.
                    if (FxQuoteService.ALREADY_USED.equals(rejected.code()) && transaction.getIdempotencyKey() != null) {
                        replay[0] = ledger.findByUserIdAndIdempotencyKey(movement.userId(),
                                transaction.getIdempotencyKey()).orElse(null);
                    }
                    // Refused before the ledger was asked to hold anything: finalize the decision as
                    // ABORTED in this commit so there is no reservation to compensate.
                    jdbc.update("""
                            UPDATE transactions_service.movement_decisions SET state = 'ABORTED', finalized = TRUE
                            WHERE operation_id = ?
                            """, operation);
                    refusal[0] = rejected;
                    return null;
                }
                ledger(operation, Action.RESERVE, movement, fx);
                transaction.setStatus(Transaction.TransactionStatus.PENDING);
                transaction.setMovementPosting(true);
                Transaction entry = ledger.saveAndFlush(transaction);
                if (outbound) limits.record(movement.userId(), amount, currency, operation.toString());
                jdbc.update("""
                        UPDATE transactions_service.movement_decisions SET state = 'READY_TO_POST', ledger_id = ?
                        WHERE operation_id = ?
                        """, entry.getId(), operation);
                return entry;
            });
        } catch (RuntimeException failure) {
            String outcome;
            try {
                // Read the decision under a fresh database lock. If the ledger is
                // unavailable, leave any account hold in place for reconciliation.
                outcome = resolve(operation);
            } catch (RuntimeException unresolved) {
                failure.addSuppressed(unresolved);
                throw pending(failure);
            }
            if ("COMMITTED".equals(outcome) || "READY_TO_POST".equals(outcome)) {
                throw pending(failure);
            }
            throw failure;
        }
        if (replay[0] != null) throw new IdempotentReplayException(replay[0]);
        if (refusal[0] != null) throw refusal[0];

        try {
            resolve(operation);
        } catch (RuntimeException failure) {
            throw pending(failure);
        }
        return ledger.findById(saved.getId()).orElseThrow();
    }

    private static ResponseStatusException pending(RuntimeException cause) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Movement outcome requires reconciliation", cause);
    }

    @Scheduled(initialDelay = 30_000, fixedDelay = 30_000)
    public void reconcilePendingMovements() {
        var unresolved = jdbc.queryForList("""
                SELECT operation_id FROM transactions_service.movement_decisions
                WHERE NOT finalized AND (state <> 'STARTED' OR created_at < ?)
                ORDER BY created_at, operation_id LIMIT 50
                """, UUID.class, LocalDateTime.now().minusSeconds(30));
        for (UUID operation : unresolved) {
            try {
                resolve(operation);
            } catch (RuntimeException failure) {
                logger.warn("Movement {} remains unresolved ({})", operation, failure.getClass().getSimpleName());
            }
        }
    }

    private void reconcile(Movement movement) {
        var unresolved = jdbc.queryForList("""
                SELECT operation_id FROM transactions_service.movement_decisions
                WHERE user_id = ? AND NOT finalized
                  AND (from_account_id IN (?, ?) OR to_account_id IN (?, ?))
                  AND (state <> 'STARTED' OR created_at < ?)
                ORDER BY created_at, operation_id
                """, UUID.class, movement.userId(), movement.fromAccountId(), movement.toAccountId(),
                movement.fromAccountId(), movement.toAccountId(), LocalDateTime.now().minusSeconds(30));
        unresolved.forEach(this::resolve);
    }

    private String resolve(UUID operation) {
        Decision decision = durable.execute(status -> {
            Decision current = lock(operation);
            if ("STARTED".equals(current.state())) {
                jdbc.update("UPDATE transactions_service.movement_decisions SET state = 'ABORTED' WHERE operation_id = ?", operation);
                return new Decision(operation, current.movement(), current.fx(), "ABORTED", false, null);
            }
            return current;
        });
        if (!decision.finalized()) {
            boolean posting = !"ABORTED".equals(decision.state());
            ledger(operation, posting ? Action.COMMIT : Action.COMPENSATE, decision.movement(), decision.fx());
            durable.executeWithoutResult(status -> {
                Decision current = lock(operation);
                if (current.finalized()) return;
                if ("READY_TO_POST".equals(current.state())) {
                    Transaction posted = ledger.findById(current.ledgerId()).orElseThrow();
                    posted.setStatus(Transaction.TransactionStatus.COMPLETED);
                    posted.setProcessedAt(LocalDateTime.now());
                    posted.setMovementPosting(false);
                    outbox.enqueue(ledger.saveAndFlush(posted));
                    if (posted.getPayeeUserId() != null) {
                        // The other customer's side, in the same commit: they see the money exactly when the
                        // payer's record completes, and are notified by their own event.
                        outbox.enqueue(ledger.saveAndFlush(Transaction.receivedFrom(posted, posted.getProcessedAt())));
                    }
                }
                jdbc.update("""
                        UPDATE transactions_service.movement_decisions SET finalized = TRUE, state = ?
                        WHERE operation_id = ?
                        """, posting ? "COMMITTED" : "ABORTED", operation);
            });
        }
        return decision.state();
    }

    private void ledger(UUID operation, Action action, Movement movement, Fx fx) {
        if (fx == null) {
            accounts.applyMovement(operation, action, movement);
        } else {
            accounts.applyMovement(operation, action, movement, fx);
        }
    }

    /**
     * The credit leg the quote prices, or null for a same-currency movement. The ledger stores two decimals, so
     * a credit that needs more (a three-decimal currency such as KWD) cannot settle.
     */
    private static Fx fxLeg(Transaction transaction) {
        if (transaction.getFxQuoteId() == null) {
            return null;
        }
        if (transaction.getFxRate() == null || transaction.getFxConvertedAmount() == null
                || transaction.getFxSourceCurrency() == null || transaction.getFxTargetCurrency() == null) {
            throw new IllegalStateException("FX transfer without a priced rate");
        }
        BigDecimal credit = transaction.getFxConvertedAmount();
        if (credit.stripTrailingZeros().scale() > 2) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_AMOUNT_PRECISION",
                    "The converted amount has more decimals than the ledger can settle in "
                            + transaction.getFxTargetCurrency());
        }
        return new Fx(transaction.getFxSourceCurrency(), credit.setScale(2, RoundingMode.UNNECESSARY),
                transaction.getFxTargetCurrency(), transaction.getFxRate().setScale(8, RoundingMode.UNNECESSARY),
                transaction.getFxQuoteId());
    }

    private Decision lock(UUID operation) {
        return jdbc.queryForObject("""
                SELECT * FROM transactions_service.movement_decisions WHERE operation_id = ? FOR UPDATE
                """, (rs, row) -> new Decision(operation, new Movement(rs.getLong("user_id"),
                rs.getObject("from_account_id", Long.class), rs.getObject("to_account_id", Long.class),
                rs.getBigDecimal("amount"), rs.getObject("to_user_id", Long.class), null, null), fx(rs), rs.getString("state"), rs.getBoolean("finalized"),
                rs.getObject("ledger_id", Long.class)), operation);
    }

    private static Fx fx(java.sql.ResultSet rs) throws java.sql.SQLException {
        UUID quote = rs.getObject("fx_quote_id", UUID.class);
        if (quote == null) {
            return null;
        }
        return new Fx(rs.getString("fx_debit_currency"), rs.getBigDecimal("fx_credit_amount"),
                rs.getString("fx_credit_currency"), rs.getBigDecimal("fx_rate"), quote);
    }
}
