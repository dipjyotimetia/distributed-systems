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
    public record Movement(long userId, Long fromAccountId, Long toAccountId, BigDecimal amount) {}
    public enum Action { RESERVE, COMMIT, COMPENSATE }
    private record Decision(UUID operation, Movement movement, String state, boolean finalized, Long ledgerId) {}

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
        if (java.util.Objects.equals(transaction.getFromAccountId(), transaction.getToAccountId())) {
            throw new IllegalArgumentException("Movement requires distinct accounts");
        }
        BigDecimal amount = transaction.getAmount().setScale(2, RoundingMode.UNNECESSARY);
        if (amount.signum() <= 0 || amount.precision() > 19) {
            throw new IllegalArgumentException("Invalid movement amount");
        }
        Movement movement = new Movement(transaction.getUserId(), transaction.getFromAccountId(), transaction.getToAccountId(), amount);
        reconcile(movement);
        UUID operation = UUID.randomUUID();
        durable.executeWithoutResult(status -> jdbc.update("""
                INSERT INTO transactions_service.movement_decisions
                    (operation_id, user_id, from_account_id, to_account_id, amount, state)
                VALUES (?, ?, ?, ?, ?, 'STARTED')
                """, operation, movement.userId(), movement.fromAccountId(), movement.toAccountId(), amount));
        Transaction saved;
        CodedProblemException[] refusal = new CodedProblemException[1];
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
                    if (transaction.getFxQuoteId() != null) fxQuotes.consume(transaction.getFxQuoteId(), movement.userId());
                } catch (CodedProblemException rejected) {
                    // Refused before the ledger was asked to hold anything: finalize the decision as
                    // ABORTED in this commit so there is no reservation to compensate.
                    jdbc.update("""
                            UPDATE transactions_service.movement_decisions SET state = 'ABORTED', finalized = TRUE
                            WHERE operation_id = ?
                            """, operation);
                    refusal[0] = rejected;
                    return null;
                }
                accounts.applyMovement(operation, Action.RESERVE, movement);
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
                return new Decision(operation, current.movement(), "ABORTED", false, null);
            }
            return current;
        });
        if (!decision.finalized()) {
            boolean posting = !"ABORTED".equals(decision.state());
            accounts.applyMovement(operation, posting ? Action.COMMIT : Action.COMPENSATE, decision.movement());
            durable.executeWithoutResult(status -> {
                Decision current = lock(operation);
                if (current.finalized()) return;
                if ("READY_TO_POST".equals(current.state())) {
                    Transaction posted = ledger.findById(current.ledgerId()).orElseThrow();
                    posted.setStatus(Transaction.TransactionStatus.COMPLETED);
                    posted.setProcessedAt(LocalDateTime.now());
                    posted.setMovementPosting(false);
                    outbox.enqueue(ledger.saveAndFlush(posted));
                }
                jdbc.update("""
                        UPDATE transactions_service.movement_decisions SET finalized = TRUE, state = ?
                        WHERE operation_id = ?
                        """, posting ? "COMMITTED" : "ABORTED", operation);
            });
        }
        return decision.state();
    }

    private Decision lock(UUID operation) {
        return jdbc.queryForObject("""
                SELECT * FROM transactions_service.movement_decisions WHERE operation_id = ? FOR UPDATE
                """, (rs, row) -> new Decision(operation, new Movement(rs.getLong("user_id"),
                rs.getObject("from_account_id", Long.class), rs.getObject("to_account_id", Long.class),
                rs.getBigDecimal("amount")), rs.getString("state"), rs.getBoolean("finalized"), rs.getObject("ledger_id", Long.class)), operation);
    }
}
