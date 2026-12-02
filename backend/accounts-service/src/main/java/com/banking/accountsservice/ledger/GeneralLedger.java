package com.banking.accountsservice.ledger;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Writes balanced journal entries. Every method requires the caller's transaction (MANDATORY) so a journal
 * can never commit without the balance change and account posting it describes, or the other way round.
 */
@Service
public class GeneralLedger {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public GeneralLedger(JdbcTemplate jdbc, Clock ledgerClock) {
        this.jdbc = jdbc;
        this.clock = ledgerClock;
    }

    public LocalDate today() {
        return LocalDate.now(clock);
    }

    /** Persists the entry and its lines and returns the entry id. */
    @Transactional(propagation = Propagation.MANDATORY)
    public long post(JournalDraft draft) {
        var keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO accounts_service.journal_entries
                        (operation_id, source, description, business_date, reverses_entry_id)
                    VALUES (?, ?, ?, ?, ?)
                    """, new String[] {"id"});
            statement.setObject(1, draft.operationId());
            statement.setString(2, draft.source());
            statement.setString(3, draft.description());
            statement.setObject(4, draft.businessDate());
            statement.setObject(5, draft.reversesEntryId());
            return statement;
        }, keys);
        long entryId = keys.getKey().longValue();
        List<Object[]> rows = new ArrayList<>();
        int lineNo = 1;
        for (JournalLine line : draft.lines()) {
            rows.add(new Object[] {entryId, lineNo++, line.gl().code(), line.customerAccountId(),
                    String.valueOf(line.side().code()), line.currency(), line.amount()});
        }
        jdbc.batchUpdate("""
                INSERT INTO accounts_service.journal_lines
                    (entry_id, line_no, gl_code, customer_account_id, side, currency, amount)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, rows);
        return entryId;
    }

    public boolean exists(UUID operationId, String source) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM accounts_service.journal_entries WHERE operation_id = ? AND source = ?
                """, Integer.class, operationId, source);
        return count != null && count > 0;
    }

    /**
     * Journal for a settled movement. Account to account: debit the source, credit the destination.
     * One-sided movements are settled against the clearing/nostro account.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public long postMovement(UUID operationId, String source, Long fromAccountId, Long toAccountId,
                             String currency, BigDecimal amount) {
        if (fromAccountId == null && toAccountId == null) {
            throw new IllegalArgumentException("A movement needs at least one customer account");
        }
        var lines = new ArrayList<JournalLine>();
        if (fromAccountId != null) {
            lines.add(JournalLine.customer(fromAccountId, Side.DEBIT, currency, amount));
        } else {
            lines.add(JournalLine.gl(GlAccount.CLEARING_NOSTRO, Side.DEBIT, currency, amount));
        }
        if (toAccountId != null) {
            lines.add(JournalLine.customer(toAccountId, Side.CREDIT, currency, amount));
        } else {
            lines.add(JournalLine.gl(GlAccount.CLEARING_NOSTRO, Side.CREDIT, currency, amount));
        }
        return post(new JournalDraft(operationId, source, null, today(), lines));
    }

    /**
     * Journal for a one-account balance change against a GL counter-account. A positive delta credits the
     * customer (and debits the counter-account); a negative delta debits the customer.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public long postSingleLeg(UUID operationId, String source, long accountId, String currency,
                              BigDecimal delta, GlAccount counter, LocalDate businessDate, String description) {
        BigDecimal amount = delta.abs();
        Side customerSide = delta.signum() > 0 ? Side.CREDIT : Side.DEBIT;
        return post(new JournalDraft(operationId, source, description, businessDate, List.of(
                JournalLine.customer(accountId, customerSide, currency, amount),
                JournalLine.gl(counter, customerSide.opposite(), currency, amount))));
    }

    /**
     * Reverses a posted entry with a contra-entry and applies the opposite balance change to every customer
     * account it touched, in this transaction. The reversal is rejected if it would overdraw a customer
     * account. Call it in its own transaction, not after loading the affected {@code Account} entities.
     * Reversing an entry twice returns the existing reversal.
     */
    @Transactional
    public long reverse(long entryId, String reason) {
        var original = jdbc.query("""
                SELECT gl_code, customer_account_id, side, currency, amount
                FROM accounts_service.journal_lines WHERE entry_id = ? ORDER BY line_no
                """, (rs, row) -> new JournalLine(GlAccount.valueOf(rs.getString("gl_code")),
                rs.getObject("customer_account_id", Long.class), Side.fromCode(rs.getString("side")),
                rs.getString("currency"), rs.getBigDecimal("amount")), entryId);
        if (original.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Journal entry not found");
        }
        var existing = jdbc.queryForList("""
                SELECT id FROM accounts_service.journal_entries WHERE reverses_entry_id = ?
                """, Long.class, entryId);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        var reversed = original.stream().map(line -> new JournalLine(line.gl(), line.customerAccountId(),
                line.side().opposite(), line.currency(), line.amount())).toList();
        UUID operation = UUID.nameUUIDFromBytes(("reversal:" + entryId).getBytes(StandardCharsets.UTF_8));

        // Lock customer accounts in id order, then move balances and record the postings.
        var deltas = new TreeMap<Long, BigDecimal>();
        for (JournalLine line : reversed) {
            if (line.customerAccountId() != null) {
                deltas.merge(line.customerAccountId(),
                        line.side() == Side.CREDIT ? line.amount() : line.amount().negate(), BigDecimal::add);
            }
        }
        for (var change : deltas.entrySet()) {
            var account = jdbc.queryForMap("""
                    SELECT balance, currency, user_id FROM accounts_service.accounts WHERE id = ? FOR UPDATE
                    """, change.getKey());
            BigDecimal next = ((BigDecimal) account.get("balance")).add(change.getValue());
            if (next.signum() < 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Reversal would overdraw account " + change.getKey());
            }
            jdbc.update("UPDATE accounts_service.accounts SET balance = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                    next, change.getKey());
            if (change.getValue().signum() != 0) {
                jdbc.update("""
                        INSERT INTO accounts_service.account_postings
                            (account_id, operation_id, currency, amount, balance_after, source, user_id)
                        VALUES (?, ?, ?, ?, ?, 'REVERSAL', ?)
                        """, change.getKey(), operation, account.get("currency"), change.getValue(), next,
                        ((Number) account.get("user_id")).longValue());
            }
        }
        return post(new JournalDraft(operation, "REVERSAL", reason, today(), entryId, reversed));
    }
}
