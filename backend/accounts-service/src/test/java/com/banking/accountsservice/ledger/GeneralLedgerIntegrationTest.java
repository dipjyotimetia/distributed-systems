package com.banking.accountsservice.ledger;

import com.banking.accountsservice.dto.AccountCreateRequest;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import com.banking.accountsservice.service.MovementReservations.Action;
import com.banking.accountsservice.service.MovementReservations.Movement;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Journals written by every balance-changing path, on the in-memory (H2) test profile. */
@SpringBootTest(properties = "ledger.test.context=general-ledger-it")
@ActiveProfiles("test")
class GeneralLedgerIntegrationTest {
    private static final AtomicLong USERS = new AtomicLong(910_000);

    @Autowired private AccountService accounts;
    @Autowired private MovementReservations reservations;
    @Autowired private GeneralLedger ledger;
    @Autowired private LedgerReconciliation reconciliation;
    @Autowired private MeterRegistry meters;
    @Autowired private JdbcTemplate jdbc;

    private final long owner = USERS.incrementAndGet();

    private long account(String balance, String currency) {
        var request = new AccountCreateRequest();
        request.setAccountType("CHECKING");
        request.setInitialBalance(new BigDecimal(balance));
        request.setCurrency(currency);
        return accounts.createAccount(request, owner).getId();
    }

    private record Leg(String gl, Long customer, String side, String currency, BigDecimal amount) {}

    private List<Leg> legs(long account, String source) {
        return jdbc.query("""
                SELECT l.gl_code, l.customer_account_id, l.side, l.currency, l.amount
                FROM accounts_service.journal_lines l JOIN accounts_service.journal_entries e ON e.id = l.entry_id
                WHERE e.source = ? AND e.id IN (SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ?)
                ORDER BY e.id, l.line_no
                """, (rs, row) -> new Leg(rs.getString(1), rs.getObject(2, Long.class), rs.getString(3),
                rs.getString(4), rs.getBigDecimal(5)), source, account);
    }

    private void assertEveryEntryBalances() {
        var unbalanced = jdbc.queryForList("""
                SELECT entry_id, currency FROM accounts_service.journal_lines GROUP BY entry_id, currency
                HAVING SUM(CASE side WHEN 'D' THEN amount ELSE -amount END) <> 0
                """);
        assertTrue(unbalanced.isEmpty(), "unbalanced journal entries: " + unbalanced);
    }

    @Test
    void openingDepositIsDebitedToClearingAndCreditedToCustomerDeposits() {
        long id = account("100.00", "USD");
        var legs = legs(id, "OPENING");
        assertEquals(2, legs.size());
        assertEquals(new Leg("CUSTOMER_DEPOSITS", id, "C", "USD", new BigDecimal("100.00")), legs.get(0));
        assertEquals(new Leg("CLEARING_NOSTRO", null, "D", "USD", new BigDecimal("100.00")), legs.get(1));
    }

    @Test
    void zeroOpeningBalanceWritesNoJournal() {
        long id = account("0.00", "USD");
        assertTrue(legs(id, "OPENING").isEmpty());
    }

    @Test
    void adminBalanceOverwriteJournalsTheDeltaAgainstSuspense() {
        long id = account("100.00", "USD");
        accounts.updateBalance(id, new BigDecimal("150.00"), owner);
        accounts.updateBalance(id, new BigDecimal("120.00"), owner);
        var legs = legs(id, "MANUAL_ADJUSTMENT");
        assertEquals(List.of(
                new Leg("CUSTOMER_DEPOSITS", id, "C", "USD", new BigDecimal("50.00")),
                new Leg("SUSPENSE", null, "D", "USD", new BigDecimal("50.00")),
                new Leg("CUSTOMER_DEPOSITS", id, "D", "USD", new BigDecimal("30.00")),
                new Leg("SUSPENSE", null, "C", "USD", new BigDecimal("30.00"))), legs);
        assertEveryEntryBalances();
    }

    @Test
    void committedTransferWritesOneBalancedJournalAndRecommitWritesNone() {
        long from = account("100.00", "USD"), to = account("5.00", "USD");
        var movement = new Movement(owner, from, to, new BigDecimal("25.00"));
        UUID operation = UUID.randomUUID();
        reservations.apply(operation, Action.RESERVE, movement);
        assertTrue(legs(from, "MOVEMENT").isEmpty(), "a hold is not a posting and must not be journaled");
        reservations.apply(operation, Action.COMMIT, movement);
        reservations.apply(operation, Action.COMMIT, movement);

        assertEquals(List.of(
                new Leg("CUSTOMER_DEPOSITS", from, "D", "USD", new BigDecimal("25.00")),
                new Leg("CUSTOMER_DEPOSITS", to, "C", "USD", new BigDecimal("25.00"))), legs(from, "MOVEMENT"));
        assertEveryEntryBalances();
    }

    @Test
    void compensatedMovementWritesNoJournal() {
        long from = account("100.00", "USD"), to = account("0.00", "USD");
        var movement = new Movement(owner, from, to, new BigDecimal("25.00"));
        UUID operation = UUID.randomUUID();
        reservations.apply(operation, Action.RESERVE, movement);
        reservations.apply(operation, Action.COMPENSATE, movement);
        assertTrue(legs(from, "MOVEMENT").isEmpty());
    }

    @Test
    void rejectedMovementLeavesNoJournal() {
        long from = account("10.00", "USD"), to = account("0.00", "USD");
        var movement = new Movement(owner, from, to, new BigDecimal("25.00"));
        assertThrows(ResponseStatusException.class,
                () -> reservations.apply(UUID.randomUUID(), Action.RESERVE, movement));
        assertTrue(legs(from, "MOVEMENT").isEmpty());
    }

    @Test
    void outboundPaymentSettlesAgainstClearing() {
        long from = account("100.00", "AUD");
        var movement = new Movement(owner, from, null, new BigDecimal("40.00"));
        UUID operation = UUID.randomUUID();
        reservations.applyOutbound(operation, Action.RESERVE, movement);
        reservations.applyOutbound(operation, Action.COMMIT, movement);
        assertEquals(List.of(
                new Leg("CUSTOMER_DEPOSITS", from, "D", "AUD", new BigDecimal("40.00")),
                new Leg("CLEARING_NOSTRO", null, "C", "AUD", new BigDecimal("40.00"))), legs(from, "OUTBOUND_PAYMENT"));
    }

    @Test
    void ledgerRefusesToPostOutsideTheCallersTransaction() {
        long id = account("10.00", "USD");
        assertThrows(IllegalTransactionStateException.class, () -> ledger.postMovement(
                UUID.randomUUID(), "MOVEMENT", id, null, "USD", BigDecimal.ONE));
    }

    @Test
    void reconciliationIsCleanAndDetectsBalanceDrift() {
        long id = account("100.00", "USD");
        var clean = reconciliation.check();
        assertEquals(0, clean.driftCount(), () -> "unexpected drift: " + clean.drifts());
        assertTrue(clean.consistent());

        // Someone edits the mutable balance behind the ledger's back.
        jdbc.update("UPDATE accounts_service.accounts SET balance = balance + 1.00 WHERE id = ?", id);
        try {
            var drifted = reconciliation.check();
            assertFalse(drifted.consistent());
            assertEquals(1, drifted.driftCount());
            var drift = drifted.drifts().get(0);
            assertEquals(id, drift.accountId());
            assertEquals(0, new BigDecimal("101.00").compareTo(drift.balance()));
            assertEquals(0, new BigDecimal("100.00").compareTo(drift.journalBalance()));
            assertEquals(1.0, meters.get("ledger.reconciliation.drift.accounts").gauge().value());
            assertSame(drifted, reconciliation.lastResult());
        } finally {
            jdbc.update("UPDATE accounts_service.accounts SET balance = balance - 1.00 WHERE id = ?", id);
        }
        assertTrue(reconciliation.check().consistent());
        assertEquals(0.0, meters.get("ledger.reconciliation.drift.accounts").gauge().value());
    }

    @Test
    void reconciliationFlagsAnAccountWithBalanceButNoJournalHistory() {
        long id = account("0.00", "USD");
        jdbc.update("UPDATE accounts_service.accounts SET balance = 7.00 WHERE id = ?", id);
        try {
            var result = reconciliation.check();
            assertEquals(List.of(id), result.drifts().stream().map(LedgerReconciliation.Drift::accountId).toList());
        } finally {
            jdbc.update("UPDATE accounts_service.accounts SET balance = 0.00 WHERE id = ?", id);
        }
    }

    @Test
    void trialBalanceBreakIsReported() {
        // H2 has no triggers, so an unbalanced entry can be forced in; Postgres rejects it (see the Postgres test).
        long id = account("0.00", "USD");
        jdbc.update("INSERT INTO accounts_service.journal_entries (operation_id, source) VALUES (?, 'TEST_BREAK')",
                UUID.randomUUID());
        Long entry = jdbc.queryForObject("SELECT MAX(id) FROM accounts_service.journal_entries", Long.class);
        jdbc.update("INSERT INTO accounts_service.journal_lines (entry_id, line_no, gl_code, side, currency, amount) VALUES (?, 1, 'SUSPENSE', 'D', 'JPY', 3.00)", entry);
        jdbc.update("INSERT INTO accounts_service.journal_lines (entry_id, line_no, gl_code, side, currency, amount) VALUES (?, 2, 'SUSPENSE', 'C', 'JPY', 1.00)", entry);
        var result = reconciliation.check();
        assertEquals(Map.of("JPY", new BigDecimal("2.00")), result.trialBalanceBreaks().stream()
                .collect(java.util.stream.Collectors.toMap(LedgerReconciliation.TrialBalanceBreak::currency,
                        b -> b.debitsMinusCredits().setScale(2))));
        jdbc.update("DELETE FROM accounts_service.journal_lines WHERE entry_id = ?", entry);
        jdbc.update("DELETE FROM accounts_service.journal_entries WHERE id = ?", entry);
        assertTrue(id > 0 && reconciliation.check().trialBalanceBreaks().isEmpty());
    }
}
