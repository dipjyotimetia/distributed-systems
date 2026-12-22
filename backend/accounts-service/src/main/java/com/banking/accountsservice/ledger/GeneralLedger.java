package com.banking.accountsservice.ledger;

import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.repository.AccountRepository;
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
import java.util.Set;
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
    private final BusinessCalendar calendar;
    private final AccountRepository accounts;

    /** Entry kinds that are never reversed: interest is linked to accruals, the others re-state balances. */
    private static final Set<String> NOT_REVERSIBLE = Set.of("INTEREST", "CARD_INTEREST", "GL_CONVERSION", "REVERSAL");

    public GeneralLedger(JdbcTemplate jdbc, Clock ledgerClock, BusinessCalendar calendar, AccountRepository accounts) {
        this.jdbc = jdbc;
        this.clock = ledgerClock;
        this.calendar = calendar;
        this.accounts = accounts;
    }

    /** The open business date: where an entry posted right now belongs (next business day after the cutoff). */
    public LocalDate businessDate() {
        return calendar.openBusinessDate(clock.instant());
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

    /** The leg of a customer's own account, on the control account its balance belongs to. */
    private JournalLine customerLeg(long accountId, Side side, String currency, BigDecimal amount) {
        boolean creditCard = !jdbc.queryForList("""
                SELECT id FROM accounts_service.accounts WHERE id = ? AND credit_limit IS NOT NULL
                """, Long.class, accountId).isEmpty();
        return creditCard ? JournalLine.creditCard(accountId, side, currency, amount)
                : JournalLine.customer(accountId, side, currency, amount);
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
            lines.add(customerLeg(fromAccountId, Side.DEBIT, currency, amount));
        } else {
            lines.add(JournalLine.gl(GlAccount.CLEARING_NOSTRO, Side.DEBIT, currency, amount));
        }
        if (toAccountId != null) {
            lines.add(customerLeg(toAccountId, Side.CREDIT, currency, amount));
        } else {
            lines.add(JournalLine.gl(GlAccount.CLEARING_NOSTRO, Side.CREDIT, currency, amount));
        }
        return post(new JournalDraft(operationId, source, null, businessDate(), lines));
    }

    /**
     * Journal for a cross-currency movement between two customer accounts. One entry, balanced in each
     * currency on its own:
     * <pre>
     *   Dr customer(from)        debitCurrency  debitAmount
     *   Cr FX_POSITION_BOUGHT    debitCurrency  debitAmount
     *   Dr FX_POSITION_SOLD      creditCurrency creditAmount
     *   Cr customer(to)          creditCurrency creditAmount
     * </pre>
     * Per currency, the net of the two FX position accounts is the bank's open position from conversions.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public long postFxMovement(UUID operationId, String source, long fromAccountId, long toAccountId,
                               String debitCurrency, BigDecimal debitAmount,
                               String creditCurrency, BigDecimal creditAmount) {
        if (debitCurrency.equals(creditCurrency)) {
            throw new IllegalArgumentException("A cross-currency movement needs two currencies");
        }
        return post(new JournalDraft(operationId, source, null, businessDate(), List.of(
                customerLeg(fromAccountId, Side.DEBIT, debitCurrency, debitAmount),
                JournalLine.gl(GlAccount.FX_POSITION_BOUGHT, Side.CREDIT, debitCurrency, debitAmount),
                JournalLine.gl(GlAccount.FX_POSITION_SOLD, Side.DEBIT, creditCurrency, creditAmount),
                customerLeg(toAccountId, Side.CREDIT, creditCurrency, creditAmount))));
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
                customerLeg(accountId, customerSide, currency, amount),
                JournalLine.gl(counter, customerSide.opposite(), currency, amount))));
    }

    /**
     * Reverses a posted entry with a contra-entry and applies the opposite balance change to every customer
     * account it touched, in this transaction. Accounts are locked with {@code findByIdForUpdate} and changed
     * through the entity, so a stale copy cannot overwrite the new balance.
     *
     * <p>Rejected with 409 when the entry is an INTEREST, CARD_INTEREST, GL_CONVERSION or REVERSAL entry, when a touched
     * account is not ACTIVE, or when a debit would take an account below its held funds (balance minus
     * holds must stay at or above zero, or a credit card's limit). Reversing an entry twice returns the existing reversal.
     */
    @Transactional
    public long reverse(long entryId, String reason) {
        var source = jdbc.queryForList("SELECT source FROM accounts_service.journal_entries WHERE id = ?",
                String.class, entryId);
        if (source.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Journal entry not found");
        }
        var existing = jdbc.queryForList("""
                SELECT id FROM accounts_service.journal_entries WHERE reverses_entry_id = ?
                """, Long.class, entryId);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        if (NOT_REVERSIBLE.contains(source.get(0))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, source.get(0) + " entries cannot be reversed");
        }
        var original = jdbc.query("""
                SELECT gl_code, customer_account_id, side, currency, amount
                FROM accounts_service.journal_lines WHERE entry_id = ? ORDER BY line_no
                """, (rs, row) -> new JournalLine(GlAccount.valueOf(rs.getString("gl_code")),
                rs.getObject("customer_account_id", Long.class), Side.fromCode(rs.getString("side")),
                rs.getString("currency"), rs.getBigDecimal("amount")), entryId);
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
            Account account = accounts.findByIdForUpdate(change.getKey()).orElseThrow(
                    () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found"));
            if (account.getStatus() != Account.Status.ACTIVE) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Account " + change.getKey() + " is not active");
            }
            BigDecimal next = account.getBalance().add(change.getValue());
            BigDecimal credit = account.isCreditCard() ? account.getCreditLimit() : BigDecimal.ZERO;
            if (change.getValue().signum() < 0) {
                BigDecimal held = jdbc.queryForObject("""
                        SELECT COALESCE(SUM(amount), 0) FROM accounts_service.movement_reservations
                        WHERE state = 'RESERVED' AND from_account_id = ?
                        """, BigDecimal.class, change.getKey());
                if (next.add(credit).subtract(held).signum() < 0) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "Reversal would overdraw account " + change.getKey() + " below its held funds");
                }
            }
            if (next.add(credit).signum() < 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Reversal would overdraw account " + change.getKey());
            }
            account.setBalance(next);
            if (change.getValue().signum() != 0) {
                jdbc.update("""
                        INSERT INTO accounts_service.account_postings
                            (account_id, operation_id, currency, amount, balance_after, source, user_id)
                        VALUES (?, ?, ?, ?, ?, 'REVERSAL', ?)
                        """, change.getKey(), operation, account.getCurrency(), change.getValue(), next,
                        account.getUserId());
            }
        }
        accounts.flush();
        return post(new JournalDraft(operation, "REVERSAL", reason, businessDate(), entryId, reversed));
    }
}
