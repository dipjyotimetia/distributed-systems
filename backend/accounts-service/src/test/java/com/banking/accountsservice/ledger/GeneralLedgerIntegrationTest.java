package com.banking.accountsservice.ledger;

import com.banking.accountsservice.dto.AccountCreateRequest;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import com.banking.accountsservice.service.MovementReservations.Action;
import com.banking.accountsservice.service.MovementReservations.Movement;
import com.banking.accountsservice.service.MovementReservations.Narrative;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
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
    @Autowired private LedgerRepair repair;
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
    void aCustomerPaysAnotherOnlyByNamingTheAccountsOwner() {
        long payee = USERS.incrementAndGet();
        long from = account("100.00", "AUD");
        var request = new AccountCreateRequest();
        request.setAccountType("CHECKING");
        request.setInitialBalance(new BigDecimal("1.00"));
        request.setCurrency("AUD");
        var destination = accounts.createAccount(request, payee);
        long to = destination.getId();

        for (Long claimed : new Long[] {null, payee + 1}) {
            assertThrows(ResponseStatusException.class, () -> reservations.apply(UUID.randomUUID(), Action.RESERVE,
                    new Movement(owner, from, to, new BigDecimal("30.00"), claimed)));
        }
        // Naming the payee does not let the payer take money out of the payee's account.
        assertThrows(ResponseStatusException.class, () -> reservations.apply(UUID.randomUUID(), Action.RESERVE,
                new Movement(owner, to, from, new BigDecimal("1.00"), payee)));

        var movement = new Movement(owner, from, to, new BigDecimal("30.00"), payee);
        UUID operation = UUID.randomUUID();
        reservations.apply(operation, Action.RESERVE, movement,
                new Narrative("Payment to Sam Lee: Rent", "Payment from Zoe Chan: Rent"));
        reservations.apply(operation, Action.COMMIT, movement, Narrative.NONE);
        reservations.apply(operation, Action.COMMIT, movement, Narrative.NONE);

        assertEquals(List.of(
                new Leg("CUSTOMER_DEPOSITS", from, "D", "AUD", new BigDecimal("30.00")),
                new Leg("CUSTOMER_DEPOSITS", to, "C", "AUD", new BigDecimal("30.00"))), legs(from, "MOVEMENT"));
        String text = "SELECT description FROM accounts_service.account_postings WHERE account_id = ? AND operation_id = ?";
        assertEquals("Payment to Sam Lee: Rent", jdbc.queryForObject(text, String.class, from, operation));
        assertEquals("Payment from Zoe Chan: Rent", jdbc.queryForObject(text, String.class, to, operation));
        assertEquals(to, accounts.resolve(destination.getBsb(), destination.getAccountNumber()).orElseThrow().getId());
        assertTrue(accounts.resolve("062000", destination.getAccountNumber()).isEmpty());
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

    private long movementEntry(UUID operation) {
        return jdbc.queryForObject("SELECT id FROM accounts_service.journal_entries WHERE operation_id = ? AND source = 'MOVEMENT'",
                Long.class, operation);
    }

    private BigDecimal balanceOf(long id) {
        return jdbc.queryForObject("SELECT balance FROM accounts_service.accounts WHERE id = ?", BigDecimal.class, id);
    }

    private UUID commitTransfer(long from, long to, String amount) {
        var movement = new Movement(owner, from, to, new BigDecimal(amount));
        UUID operation = UUID.randomUUID();
        reservations.apply(operation, Action.RESERVE, movement);
        reservations.apply(operation, Action.COMMIT, movement);
        return operation;
    }

    @Test
    void reversalPostsAContraEntryRestoresBalancesAndIsIdempotent() {
        long from = account("100.00", "USD"), to = account("0.00", "USD");
        long original = movementEntry(commitTransfer(from, to, "30.00"));

        long reversal = ledger.reverse(original, "customer dispute");

        assertEquals(reversal, ledger.reverse(original, "customer dispute"));
        assertEquals(0, new BigDecimal("100.00").compareTo(balanceOf(from)));
        assertEquals(0, new BigDecimal("0.00").compareTo(balanceOf(to)));
        assertEquals(original, jdbc.queryForObject(
                "SELECT reverses_entry_id FROM accounts_service.journal_entries WHERE id = ?", Long.class, reversal));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.account_postings WHERE account_id = ? AND source = 'REVERSAL'",
                Integer.class, from));
        assertTrue(reconciliation.check().drifts().stream().noneMatch(d -> d.accountId() == from || d.accountId() == to));
        assertEveryEntryBalances();
    }

    @Test
    void reversalIsRejectedForAccountsThatAreNotActive() {
        long from = account("100.00", "USD"), to = account("0.00", "USD");
        long original = movementEntry(commitTransfer(from, to, "30.00"));
        jdbc.update("UPDATE accounts_service.accounts SET status = 'FROZEN' WHERE id = ?", to);

        var error = assertThrows(ResponseStatusException.class, () -> ledger.reverse(original, "late"));

        assertEquals(409, error.getStatusCode().value());
        assertEquals(0, new BigDecimal("30.00").compareTo(balanceOf(to)));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.journal_entries WHERE reverses_entry_id = ?", Integer.class, original));
    }

    @Test
    void reversalCannotTakeAnAccountBelowItsHeldFunds() {
        long from = account("100.00", "USD"), middle = account("0.00", "USD"), last = account("0.00", "USD");
        long original = movementEntry(commitTransfer(from, middle, "30.00"));
        var spend = new Movement(owner, middle, last, new BigDecimal("25.00"));
        reservations.apply(UUID.randomUUID(), Action.RESERVE, spend); // 25 of the 30 is held

        var error = assertThrows(ResponseStatusException.class, () -> ledger.reverse(original, "dispute"));

        assertEquals(409, error.getStatusCode().value());
        assertEquals(0, new BigDecimal("30.00").compareTo(balanceOf(middle)));
        assertEquals(0, new BigDecimal("70.00").compareTo(balanceOf(from)));
    }

    @Test
    void interestConversionAndReversalEntriesCannotBeReversed() {
        for (String source : List.of("INTEREST", "GL_CONVERSION", "REVERSAL")) {
            jdbc.update("INSERT INTO accounts_service.journal_entries (operation_id, source) VALUES (?, ?)", UUID.randomUUID(), source);
            long entry = jdbc.queryForObject("SELECT MAX(id) FROM accounts_service.journal_entries", Long.class);
            jdbc.update("INSERT INTO accounts_service.journal_lines (entry_id, line_no, gl_code, side, currency, amount) VALUES (?, 1, 'SUSPENSE', 'D', 'USD', 1.00)", entry);
            jdbc.update("INSERT INTO accounts_service.journal_lines (entry_id, line_no, gl_code, side, currency, amount) VALUES (?, 2, 'FEE_INCOME', 'C', 'USD', 1.00)", entry);
            var error = assertThrows(ResponseStatusException.class, () -> ledger.reverse(entry, "no"), source);
            assertEquals(409, error.getStatusCode().value(), source);
        }
    }

    @Test
    void repairTopsUpOnlyDriftingAccountsAndIsIdempotent() {
        long up = account("100.00", "USD"), down = account("50.00", "USD"), fine = account("10.00", "USD");
        jdbc.update("UPDATE accounts_service.accounts SET balance = 107.50 WHERE id = ?", up);
        jdbc.update("UPDATE accounts_service.accounts SET balance = 20.00 WHERE id = ?", down);

        var repaired = repair.repair();

        var byId = repaired.stream().collect(java.util.stream.Collectors.toMap(LedgerRepair.Repaired::accountId, r -> r));
        assertEquals(0, new BigDecimal("7.50").compareTo(byId.get(up).topUp()));
        assertEquals(0, new BigDecimal("-30.00").compareTo(byId.get(down).topUp()));
        assertFalse(byId.containsKey(fine));
        assertEquals(List.of(
                new Leg("CUSTOMER_DEPOSITS", up, "C", "USD", new BigDecimal("7.50")),
                new Leg("OPENING_BALANCE_EQUITY", null, "D", "USD", new BigDecimal("7.50"))), legs(up, "GL_CONVERSION"));
        assertEquals(List.of(
                new Leg("CUSTOMER_DEPOSITS", down, "D", "USD", new BigDecimal("30.00")),
                new Leg("OPENING_BALANCE_EQUITY", null, "C", "USD", new BigDecimal("30.00"))), legs(down, "GL_CONVERSION"));
        assertTrue(reconciliation.check().drifts().stream().noneMatch(d -> d.accountId() == up || d.accountId() == down));
        assertTrue(repair.repair().stream().noneMatch(r -> r.accountId() == up || r.accountId() == down));
        assertEveryEntryBalances();
    }

    @Test
    void reconciliationLeaseIsExclusiveUntilItLapses() {
        jdbc.update("UPDATE accounts_service.reconciliation_lease SET claimed_until = NULL");
        assertTrue(reconciliation.tryAcquireLease(java.time.Duration.ofMinutes(10)));
        assertFalse(reconciliation.tryAcquireLease(java.time.Duration.ofMinutes(10)));
        jdbc.update("UPDATE accounts_service.reconciliation_lease SET claimed_until = TIMESTAMP WITH TIME ZONE '2000-01-01 00:00:00+00:00'");
        assertTrue(reconciliation.tryAcquireLease(java.time.Duration.ofMinutes(10)));
    }

    @Test
    void incrementalReconciliationStartsFromTheLatestSnapshot() {
        long id = account("100.00", "USD");
        LocalDate opened = jdbc.queryForObject("""
                SELECT business_date FROM accounts_service.journal_entries
                WHERE id IN (SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ?)
                """, LocalDate.class, id);
        jdbc.update("""
                INSERT INTO accounts_service.account_eod_snapshots (account_id, business_date, account_type, status, currency, balance, held)
                VALUES (?, ?, 'CHECKING', 'ACTIVE', 'USD', 100.00, 0.00)
                """, id, opened);
        accounts.updateBalance(id, new BigDecimal("130.00"), owner);
        jdbc.update("""
                UPDATE accounts_service.journal_entries SET business_date = ? WHERE source = 'MANUAL_ADJUSTMENT'
                AND id IN (SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ?)
                """, opened.plusDays(1), id);
        assertTrue(reconciliation.check(false).consistent());
        assertTrue(reconciliation.check(true).consistent());

        // Damage to an entry older than the snapshot is trusted away by the incremental check, found by the full one.
        jdbc.update("""
                UPDATE accounts_service.journal_lines SET amount = amount + 1.00 WHERE side = 'C' AND customer_account_id = ?
                AND entry_id IN (SELECT id FROM accounts_service.journal_entries WHERE source = 'OPENING')
                """, id);
        try {
            assertTrue(reconciliation.check(false).drifts().stream().noneMatch(d -> d.accountId() == id));
            assertTrue(reconciliation.check(true).drifts().stream().anyMatch(d -> d.accountId() == id));
        } finally {
            jdbc.update("""
                    UPDATE accounts_service.journal_lines SET amount = amount - 1.00 WHERE side = 'C' AND customer_account_id = ?
                    AND entry_id IN (SELECT id FROM accounts_service.journal_entries WHERE source = 'OPENING')
                    """, id);
        }
    }

    @Test
    void accountCannotBeClosedWhileItHoldsPostableAccruedInterest() {
        long id = account("0.00", "USD");
        jdbc.update("""
                INSERT INTO accounts_service.interest_accruals (account_id, business_date, days, principal, annual_rate, amount)
                VALUES (?, DATE '2026-01-05', 1, 10.00, 0.0365, 0.05000000)
                """, id);
        var error = assertThrows(ResponseStatusException.class,
                () -> accounts.updateAccount(id, owner, null, com.banking.accountsservice.entity.Account.Status.CLOSED));
        assertEquals(409, error.getStatusCode().value());

        // Less than one cent would never be posted, so it does not hold the account open.
        jdbc.update("UPDATE accounts_service.interest_accruals SET amount = 0.00400000 WHERE account_id = ?", id);
        assertEquals(com.banking.accountsservice.entity.Account.Status.CLOSED,
                accounts.updateAccount(id, owner, null, com.banking.accountsservice.entity.Account.Status.CLOSED).getStatus());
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
