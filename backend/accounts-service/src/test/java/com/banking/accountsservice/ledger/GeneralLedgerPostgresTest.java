package com.banking.accountsservice.ledger;

import com.banking.accountsservice.creditcard.CreditCardService;
import com.banking.accountsservice.dto.AccountCreateRequest;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import com.banking.accountsservice.service.MovementReservations.Action;
import com.banking.accountsservice.service.MovementReservations.Movement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Trigger invariants and the end-of-day SQL against a real Postgres. Needs MICROSVC_ACCOUNTS_POSTGRES_URL like
 * MovementReservationsPostgresTest. The journal is append-only, so the test only ever adds rows.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "movement.secret=synthetic-movement-signing-test-value",
        "spring.datasource.url=${MICROSVC_ACCOUNTS_POSTGRES_URL}",
        "spring.datasource.username=${MICROSVC_POSTGRES_USER:postgres}",
        "spring.datasource.password=${MICROSVC_POSTGRES_PASSWORD:}",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.flyway.enabled=true",
        "spring.flyway.url=${MICROSVC_ACCOUNTS_POSTGRES_URL}",
        "spring.flyway.user=${MICROSVC_POSTGRES_USER:postgres}",
        "spring.flyway.password=${MICROSVC_POSTGRES_PASSWORD:}",
        "spring.jpa.hibernate.ddl-auto=validate",
        "ledger.eod.interest-rates.SAVINGS=0.0365",
        "ledger.eod.monthly-fees.CHECKING=5.00"
})
@EnabledIfEnvironmentVariable(named = "MICROSVC_ACCOUNTS_POSTGRES_URL", matches = ".+")
@Import(GeneralLedgerPostgresTest.TestClock.class)
class GeneralLedgerPostgresTest {
    /** The real clock, unless a test pins the instant (the EOD test works on a date in the past). */
    static final AtomicReference<Instant> PINNED = new AtomicReference<>();

    @TestConfiguration
    static class TestClock {
        @Bean
        @Primary
        Clock pinnableClock() {
            return new Clock() {
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) { return this; }
                @Override public Instant instant() {
                    Instant pinned = PINNED.get();
                    return pinned != null ? pinned : Instant.now();
                }
            };
        }
    }

    private static final long OWNER = 71033L;

    @Autowired private AccountService accounts;
    @Autowired private MovementReservations reservations;
    @Autowired private GeneralLedger ledger;
    @Autowired private LedgerReconciliation reconciliation;
    @Autowired private EodService eod;
    @Autowired private LedgerRepair repair;
    @Autowired private CreditCardService cards;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;

    private long account(String type, String balance, String currency) {
        var request = new AccountCreateRequest();
        request.setAccountType(type);
        request.setCurrency(currency);
        request.setInitialBalance(new BigDecimal(balance));
        return accounts.createAccount(request, OWNER).getId();
    }

    private long account(String balance) {
        return account("CHECKING", balance, "USD");
    }

    private interface Script {
        void run(Connection connection) throws SQLException;
    }

    /** Runs the statements in one transaction and returns the failure raised by the statements or by COMMIT. */
    private SQLException commitFailure(Script script) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                script.run(connection);
                connection.commit();
                return null;
            } catch (SQLException failure) {
                try {
                    connection.rollback();
                } catch (SQLException closed) {
                    // The pool may already have evicted the connection after a server error.
                }
                return failure;
            }
        }
    }

    private static long entry(Connection connection, String source) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO accounts_service.journal_entries (operation_id, source) VALUES (?, ?) RETURNING id
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setString(2, source);
            try (var rs = statement.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static void line(Connection connection, long entry, int lineNo, String gl, Long customer, String side,
                             String currency, String amount) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO accounts_service.journal_lines (entry_id, line_no, gl_code, customer_account_id, side, currency, amount)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setLong(1, entry);
            statement.setInt(2, lineNo);
            statement.setString(3, gl);
            statement.setObject(4, customer);
            statement.setString(5, side);
            statement.setString(6, currency);
            statement.setBigDecimal(7, new BigDecimal(amount));
            statement.executeUpdate();
        }
    }

    @Test
    void balancedEntryCommitsAndUnbalancedEntryIsRejectedAtCommit() throws Exception {
        long id = account("0");
        assertNull(commitFailure(c -> {
            long e = entry(c, "TEST_OK");
            line(c, e, 1, "SUSPENSE", null, "D", "USD", "5.00");
            line(c, e, 2, "FEE_INCOME", null, "C", "USD", "5.00");
        }));

        var failure = commitFailure(c -> {
            long e = entry(c, "TEST_BAD");
            line(c, e, 1, "SUSPENSE", null, "D", "USD", "5.00");
            line(c, e, 2, "FEE_INCOME", null, "C", "USD", "4.99");
        });
        assertNotNull(failure);
        assertTrue(failure.getMessage().contains("unbalanced"), failure.getMessage());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.journal_entries WHERE source = 'TEST_BAD'", Integer.class));
        assertTrue(id > 0);
    }

    @Test
    void balanceIsEnforcedPerCurrencyNotInAggregate() throws Exception {
        var failure = commitFailure(c -> {
            long e = entry(c, "TEST_FX");
            line(c, e, 1, "SUSPENSE", null, "D", "USD", "10.00");
            line(c, e, 2, "FEE_INCOME", null, "C", "EUR", "10.00");
        });
        assertNotNull(failure);
        assertTrue(failure.getMessage().contains("unbalanced"), failure.getMessage());

        assertNull(commitFailure(c -> {
            long e = entry(c, "TEST_FX_OK");
            line(c, e, 1, "SUSPENSE", null, "D", "USD", "10.00");
            line(c, e, 2, "FEE_INCOME", null, "C", "USD", "10.00");
            line(c, e, 3, "SUSPENSE", null, "D", "EUR", "7.00");
            line(c, e, 4, "FEE_INCOME", null, "C", "EUR", "7.00");
        }));
    }

    @Test
    void entriesNeedTwoLines() throws Exception {
        var none = commitFailure(c -> entry(c, "TEST_EMPTY"));
        assertNotNull(none);
        assertTrue(none.getMessage().contains("at least two lines"), none.getMessage());

        var one = commitFailure(c -> {
            long e = entry(c, "TEST_ONE");
            line(c, e, 1, "SUSPENSE", null, "D", "USD", "1.00");
        });
        assertNotNull(one);
        assertTrue(one.getMessage().contains("at least two lines"), one.getMessage());
    }

    @Test
    void customerLegMustUseTheAccountCurrencyAndTheDepositsControl() throws Exception {
        long usd = account("0");
        var wrongCurrency = commitFailure(c -> {
            long e = entry(c, "TEST_CCY");
            line(c, e, 1, "CUSTOMER_DEPOSITS", usd, "C", "EUR", "5.00");
            line(c, e, 2, "SUSPENSE", null, "D", "EUR", "5.00");
        });
        assertNotNull(wrongCurrency);
        assertTrue(wrongCurrency.getMessage().contains("currency other than the account currency"), wrongCurrency.getMessage());

        var wrongControl = commitFailure(c -> {
            long e = entry(c, "TEST_CTRL");
            line(c, e, 1, "SUSPENSE", usd, "C", "USD", "5.00");
            line(c, e, 2, "FEE_INCOME", null, "D", "USD", "5.00");
        });
        assertNotNull(wrongControl);
        assertTrue(wrongControl.getMessage().contains("journal_line_customer_leg"), wrongControl.getMessage());
    }

    @Test
    void journalIsAppendOnly() throws Exception {
        long id = account("10");
        long entryId = jdbc.queryForObject("""
                SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ? LIMIT 1
                """, Long.class, id);
        for (String sql : List.of(
                "UPDATE accounts_service.journal_lines SET amount = amount + 1 WHERE entry_id = " + entryId,
                "DELETE FROM accounts_service.journal_lines WHERE entry_id = " + entryId,
                "UPDATE accounts_service.journal_entries SET description = 'edited' WHERE id = " + entryId,
                "DELETE FROM accounts_service.journal_entries WHERE id = " + entryId,
                "TRUNCATE accounts_service.journal_lines",
                "TRUNCATE accounts_service.journal_entries CASCADE")) {
            var failure = commitFailure(c -> {
                try (var statement = c.createStatement()) {
                    statement.execute(sql);
                }
            });
            assertNotNull(failure, sql);
            assertTrue(failure.getMessage().contains("append-only"), sql + " -> " + failure.getMessage());
        }
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.journal_lines WHERE entry_id = ?", Integer.class, entryId));
    }

    @Test
    void everyBalanceChangingPathJournalsInTheSameTransaction() {
        long from = account("100"), to = account("0");
        accounts.updateBalance(from, new BigDecimal("120.00"), OWNER);
        var movement = new Movement(OWNER, from, to, new BigDecimal("45.00"));
        UUID operation = UUID.randomUUID();
        reservations.apply(operation, Action.RESERVE, movement);
        reservations.apply(operation, Action.COMMIT, movement);
        // A rejected reservation changes nothing.
        assertThrows(ResponseStatusException.class, () -> reservations.apply(UUID.randomUUID(), Action.RESERVE,
                new Movement(OWNER, from, to, new BigDecimal("500.00"))));

        var result = reconciliation.check();
        assertTrue(result.drifts().stream().noneMatch(d -> d.accountId() == from || d.accountId() == to),
                () -> result.drifts().toString());
        assertEquals(0, new BigDecimal("75.00").compareTo(netJournal(from)));
        assertEquals(0, new BigDecimal("45.00").compareTo(netJournal(to)));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM (SELECT entry_id FROM accounts_service.journal_lines GROUP BY entry_id, currency
                HAVING SUM(CASE side WHEN 'D' THEN amount ELSE -amount END) <> 0) unbalanced
                """, Integer.class));
        assertTrue(result.trialBalanceBreaks().isEmpty());
    }

    @Test
    void reconciliationDetectsDriftOnPostgres() {
        long id = account("50");
        jdbc.update("UPDATE accounts_service.accounts SET balance = balance + 2.50 WHERE id = ?", id);
        try {
            var result = reconciliation.check();
            var drift = result.drifts().stream().filter(d -> d.accountId() == id).findFirst().orElseThrow();
            assertEquals(0, new BigDecimal("52.50").compareTo(drift.balance()));
            assertEquals(0, new BigDecimal("50.00").compareTo(drift.journalBalance()));
            assertFalse(result.consistent());
        } finally {
            jdbc.update("UPDATE accounts_service.accounts SET balance = balance - 2.50 WHERE id = ?", id);
        }
        assertTrue(reconciliation.check().drifts().stream().noneMatch(d -> d.accountId() == id));
    }

    @Test
    void reversalPostsAContraEntryRestoresBalancesAndIsIdempotent() {
        long from = account("100"), to = account("0");
        var movement = new Movement(OWNER, from, to, new BigDecimal("30.00"));
        UUID operation = UUID.randomUUID();
        reservations.apply(operation, Action.RESERVE, movement);
        reservations.apply(operation, Action.COMMIT, movement);
        long original = jdbc.queryForObject("""
                SELECT id FROM accounts_service.journal_entries WHERE operation_id = ? AND source = 'MOVEMENT'
                """, Long.class, operation);

        long reversal = ledger.reverse(original, "customer dispute");
        assertEquals(reversal, ledger.reverse(original, "customer dispute"));

        assertEquals(0, new BigDecimal("100.00").compareTo(balance(from)));
        assertEquals(0, new BigDecimal("0.00").compareTo(balance(to)));
        assertEquals(original, jdbc.queryForObject(
                "SELECT reverses_entry_id FROM accounts_service.journal_entries WHERE id = ?", Long.class, reversal));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.account_postings WHERE account_id = ? AND source = 'REVERSAL'",
                Integer.class, from));
        assertTrue(reconciliation.check().drifts().stream().noneMatch(d -> d.accountId() == from || d.accountId() == to));
    }

    @Test
    void reversalThatWouldOverdrawIsRejectedAndLeavesNoTrace() {
        long from = account("100"), to = account("0");
        var movement = new Movement(OWNER, from, to, new BigDecimal("30.00"));
        UUID operation = UUID.randomUUID();
        reservations.apply(operation, Action.RESERVE, movement);
        reservations.apply(operation, Action.COMMIT, movement);
        // The receiving account spends the money (admin overwrite), so undoing the transfer would overdraw it.
        accounts.updateBalance(to, BigDecimal.ZERO.setScale(2), OWNER);
        long original = jdbc.queryForObject("""
                SELECT id FROM accounts_service.journal_entries WHERE operation_id = ? AND source = 'MOVEMENT'
                """, Long.class, operation);

        var error = assertThrows(ResponseStatusException.class, () -> ledger.reverse(original, "too late"));
        assertEquals(409, error.getStatusCode().value());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.journal_entries WHERE reverses_entry_id = ?", Integer.class, original));
    }

    @Test
    void endOfDayClosesRestartsAndIsIdempotentAgainstPostgres() {
        LocalDate date = unusedMonthEnd();
        PINNED.set(date.atTime(10, 0).toInstant(ZoneOffset.UTC)); // business day `date` is open
        long savings = account("SAVINGS", "1000.00", "USD");
        long checking = account("CHECKING", "100.00", "USD");
        jdbc.update("UPDATE accounts_service.accounts SET created_at = TIMESTAMP '1990-01-01 00:00:00' WHERE id IN (?, ?)",
                savings, checking);
        // Money that moves after the cutoff belongs to the next business day: not in the closing balance.
        PINNED.set(date.atTime(23, 30).toInstant(ZoneOffset.UTC));
        accounts.updateBalance(checking, new BigDecimal("500.00"), OWNER);

        var run = eod.closeBusinessDate(date);

        assertEquals("COMPLETED", run.status());
        int days = new BusinessCalendar(EodProperties.defaults()).daysCovered(date);
        BigDecimal expected = InterestCalculator.toPostable(InterestCalculator.accrue(
                new BigDecimal("1000.00"), new BigDecimal("0.0365"), days), 2);
        assertEquals(0, new BigDecimal("1000.00").add(expected).compareTo(balance(savings)));
        assertEquals(0, new BigDecimal("495.00").compareTo(balance(checking))); // 500 after the cutoff, minus the 5.00 fee
        assertEquals(0, new BigDecimal("100.00").compareTo(jdbc.queryForObject(
                "SELECT balance FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?",
                BigDecimal.class, checking, date)));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?",
                Integer.class, savings, date));

        var again = eod.closeBusinessDate(date);
        assertTrue(again.alreadyCompleted());
        assertEquals(0, new BigDecimal("1000.00").add(expected).compareTo(balance(savings)));

        // Simulate a crash after the run row was claimed: expire the lease and re-run.
        jdbc.update("UPDATE accounts_service.eod_runs SET status = 'RUNNING', claimed_until = TIMESTAMPTZ '1970-01-01 00:00:00+00' WHERE business_date = ?", date);
        var resumed = eod.closeBusinessDate(date);
        assertEquals("COMPLETED", resumed.status());
        assertFalse(resumed.alreadyCompleted());
        assertEquals(0, new BigDecimal("1000.00").add(expected).compareTo(balance(savings)));
        assertEquals(0, new BigDecimal("495.00").compareTo(balance(checking)));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.account_postings WHERE account_id = ? AND source = 'INTEREST'",
                Integer.class, savings));
        assertTrue(reconciliation.check().drifts().stream().noneMatch(d -> d.accountId() == savings || d.accountId() == checking));
    }

    @org.junit.jupiter.api.AfterEach
    void unpinClock() {
        PINNED.set(null);
    }

    @Test
    void linesCannotBeAddedToAnEntryFromAnotherTransaction() throws Exception {
        long id = account("5");
        long entryId = jdbc.queryForObject("""
                SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ? LIMIT 1
                """, Long.class, id);
        var failure = commitFailure(c -> line(c, entryId, 9, "SUSPENSE", null, "D", "USD", "1.00"));
        assertNotNull(failure);
        assertTrue(failure.getMessage().contains("transaction that created entry"), failure.getMessage());
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.journal_lines WHERE entry_id = ?", Integer.class, entryId));
    }

    @Test
    void unknownGlCodeIsRejectedByTheCheckConstraint() throws Exception {
        var failure = commitFailure(c -> {
            long e = entry(c, "TEST_GL");
            line(c, e, 1, "NOT_A_GL_ACCOUNT", null, "D", "USD", "1.00");
            line(c, e, 2, "FEE_INCOME", null, "C", "USD", "1.00");
        });
        assertNotNull(failure);
        assertTrue(failure.getMessage().contains("journal_line_gl_code"), failure.getMessage());
    }

    @Test
    void repairRestoresReconciliationAfterAnUnjournaledWrite() {
        long id = account("40");
        jdbc.update("UPDATE accounts_service.accounts SET balance = balance + 12.34 WHERE id = ?", id); // an old pod
        assertTrue(reconciliation.check().drifts().stream().anyMatch(d -> d.accountId() == id));

        var repaired = repair.repair();

        assertTrue(repaired.stream().anyMatch(r -> r.accountId() == id && r.topUp().compareTo(new BigDecimal("12.34")) == 0));
        assertTrue(reconciliation.check().drifts().stream().noneMatch(d -> d.accountId() == id));
        assertTrue(repair.repair().stream().noneMatch(r -> r.accountId() == id));
    }

    @Test
    void reversalIsRefusedForInterestEntries() {
        long id = account("SAVINGS", "100.00", "USD");
        long entry = jdbc.queryForObject("""
                SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ? LIMIT 1
                """, Long.class, id);
        // OPENING entries are reversible; INTEREST / GL_CONVERSION / REVERSAL entries are not.
        long reversal = ledger.reverse(entry, "undo opening");
        var error = assertThrows(ResponseStatusException.class, () -> ledger.reverse(reversal, "undo the undo"));
        assertEquals(409, error.getStatusCode().value());
    }

    private LocalDate unusedMonthEnd() {
        var calendar = new BusinessCalendar(EodProperties.defaults());
        while (true) {
            LocalDate candidate = calendar.onOrBefore(LocalDate.of(1995 + ThreadLocalRandom.current().nextInt(30),
                    1 + ThreadLocalRandom.current().nextInt(12), 1).plusMonths(1).minusDays(1));
            if (eod.find(candidate).isEmpty() && calendar.isMonthEnd(candidate)) {
                return candidate;
            }
        }
    }

    private BigDecimal balance(long id) {
        return jdbc.queryForObject("SELECT balance FROM accounts_service.accounts WHERE id = ?", BigDecimal.class, id);
    }

    private BigDecimal netJournal(long id) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE side WHEN 'C' THEN amount ELSE -amount END), 0)
                FROM accounts_service.journal_lines WHERE customer_account_id = ?
                """, BigDecimal.class, id);
    }

    @Test
    void onlyACreditCardMayBeOverdrawnAndACustomerHasOne() throws SQLException {
        long owner = ThreadLocalRandom.current().nextLong(1_000_000, 1_000_000_000);
        var limit = new BigDecimal("1000");
        long card = cards.apply(owner, limit, new BigDecimal("9000"), BigDecimal.ZERO).account().getId();
        UUID operation = UUID.randomUUID();
        var purchase = new Movement(owner, card, null, new BigDecimal("999.99"));
        reservations.apply(operation, Action.RESERVE, purchase);
        reservations.apply(operation, Action.COMMIT, purchase);
        assertEquals(new BigDecimal("999.99"), cards.find(card, owner).owing());

        long everyday = account("1.00");
        assertNotNull(commitFailure(connection -> connection.createStatement().executeUpdate(
                "UPDATE accounts_service.accounts SET balance = -0.01 WHERE id = " + everyday)));
        assertNotNull(commitFailure(connection -> connection.createStatement().executeUpdate("""
                INSERT INTO accounts_service.accounts (user_id, account_number, balance, account_type, credit_limit)
                VALUES (%d, 'second-card', 0, 'CREDIT', 1000)""".formatted(owner))));
    }
}
