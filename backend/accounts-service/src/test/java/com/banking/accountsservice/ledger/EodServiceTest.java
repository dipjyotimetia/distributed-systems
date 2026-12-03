package com.banking.accountsservice.ledger;

import com.banking.accountsservice.dto.AccountCreateRequest;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * End-of-day behaviour on the in-memory profile. Accounts are opened on Monday 5 January 2026 (the open
 * business date then), and dates are closed at the end of 2026, long after their cutoff. Rates: SAVINGS 3.65%
 * (0.10 per 1000 per day), INVESTMENT 1% (application.yml), CHECKING fee 5.00. 2026-01-30, 2026-02-27,
 * 2026-05-29 and 2026-06-30 are the last business days of their months.
 */
@SpringBootTest(properties = {
        "ledger.test.context=eod-it",
        "ledger.eod.interest-rates.SAVINGS=0.0365",
        "ledger.eod.monthly-fees.CHECKING=5.00"})
@ActiveProfiles("test")
@Import(EodServiceTest.MovableClock.class)
class EodServiceTest {
    private static final AtomicLong USERS = new AtomicLong(920_000);
    private static final Instant OPENING = Instant.parse("2026-01-05T10:00:00Z");
    private static final Instant CLOSING = Instant.parse("2026-12-31T12:00:00Z");
    static final AtomicReference<Instant> NOW = new AtomicReference<>(OPENING);

    @TestConfiguration
    static class MovableClock {
        @Bean
        @Primary
        Clock testClock() {
            return new Clock() {
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) { return this; }
                @Override public Instant instant() { return NOW.get(); }
            };
        }
    }

    @Autowired private EodService eod;
    @Autowired private AccountService accounts;
    @Autowired private LedgerReconciliation reconciliation;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private MovementReservations reservations;

    private long owner;

    @BeforeEach
    void freshOwner() {
        owner = USERS.incrementAndGet();
        NOW.set(OPENING);
        Mockito.reset(reservations);
        // Dates are closed out of order across tests; the incremental reconciliation assumes snapshots are the
        // newest data, so each test starts without other tests' snapshots.
        jdbc.update("DELETE FROM accounts_service.account_eod_snapshots");
    }

    private long account(String type, String balance) {
        return account(type, balance, "USD");
    }

    private long account(String type, String balance, String currency) {
        NOW.set(OPENING);
        var request = new AccountCreateRequest();
        request.setAccountType(type);
        request.setInitialBalance(new BigDecimal(balance));
        request.setCurrency(currency);
        long id = accounts.createAccount(request, owner).getId();
        // The row's own creation time predates every date under test.
        jdbc.update("UPDATE accounts_service.accounts SET created_at = TIMESTAMP '2026-01-01 00:00:00' WHERE id = ?", id);
        return id;
    }

    private EodService.Run close(LocalDate date) {
        NOW.set(CLOSING);
        return eod.closeBusinessDate(date);
    }

    private BigDecimal balance(long id) {
        return jdbc.queryForObject("SELECT balance FROM accounts_service.accounts WHERE id = ?", BigDecimal.class, id);
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private void assertBalance(String expected, long id) {
        assertEquals(0, new BigDecimal(expected).compareTo(balance(id)), "balance of " + id + " was " + balance(id));
    }

    private BigDecimal snapshotBalance(long id, LocalDate date) {
        return jdbc.queryForObject(
                "SELECT balance FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?",
                BigDecimal.class, id, date);
    }

    @Test
    void monthEndCloseAccruesPostsInterestChargesFeeAndSnapshots() {
        long savings = account("SAVINGS", "1000.00");
        long investment = account("INVESTMENT", "500.00");
        long checking = account("CHECKING", "100.00");
        long poor = account("CHECKING", "3.00");
        LocalDate friday = LocalDate.of(2026, 1, 30);

        var run = close(friday);

        assertEquals("COMPLETED", run.status());
        assertFalse(run.alreadyCompleted());
        // Friday's close covers Friday, Saturday and Sunday: 1000 * 3.65% * 3 / 365 = 0.30.
        assertEquals(0, new BigDecimal("0.30000000").compareTo(jdbc.queryForObject(
                "SELECT amount FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?",
                BigDecimal.class, savings, friday)));
        assertEquals(3, count("SELECT days FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?", savings, friday));
        assertEquals(0, new BigDecimal("1000.00").compareTo(jdbc.queryForObject(
                "SELECT principal FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?",
                BigDecimal.class, savings, friday)));
        assertBalance("1000.30", savings);
        assertBalance("500.04", investment);   // 500 * 1% * 3 / 365 = 0.04109589, posted rounded down
        assertBalance("95.00", checking);      // fee, no interest on CHECKING
        assertBalance("0.00", poor);           // fee capped at the available balance
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ?", checking));

        // The sub-cent remainder is carried, not dropped.
        assertEquals(0, new BigDecimal("0.00109589").compareTo(jdbc.queryForObject(
                "SELECT residue FROM accounts_service.interest_carry WHERE account_id = ?", BigDecimal.class, investment)));
        // A fee that could not be collected in full is recorded as arrears.
        assertEquals(0, new BigDecimal("2.00").compareTo(jdbc.queryForObject(
                "SELECT shortfall FROM accounts_service.fee_arrears WHERE account_id = ? AND period = '2026-01'",
                BigDecimal.class, poor)));
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.fee_arrears WHERE account_id = ?", checking));

        // Accruals are marked as posted and the interest has its own balanced journal, effective Monday.
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ? AND posted_entry_id IS NULL", savings));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM accounts_service.journal_lines l JOIN accounts_service.journal_entries e ON e.id = l.entry_id
                WHERE e.source = 'INTEREST' AND l.gl_code = 'INTEREST_EXPENSE' AND l.side = 'D' AND l.amount = 0.30
                  AND e.id IN (SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ?)
                """, savings));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM accounts_service.journal_lines l JOIN accounts_service.journal_entries e ON e.id = l.entry_id
                WHERE e.source = 'MAINT_FEE' AND l.gl_code = 'FEE_INCOME' AND l.side = 'C' AND l.amount = 5.00
                  AND e.id IN (SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ?)
                """, checking));
        assertEquals(LocalDate.of(2026, 2, 2), jdbc.queryForObject("""
                SELECT business_date FROM accounts_service.journal_entries e
                WHERE e.source = 'INTEREST' AND e.id IN (SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ?)
                """, LocalDate.class, savings));

        // The snapshot is the closing balance at the cutoff: interest and fee take effect the next business day.
        assertEquals(0, new BigDecimal("1000.00").compareTo(snapshotBalance(savings, friday)));
        assertEquals(0, new BigDecimal("100.00").compareTo(snapshotBalance(checking, friday)));
        assertEquals("CHECKING", jdbc.queryForObject(
                "SELECT account_type FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?",
                String.class, checking, friday));

        assertTrue(reconciliation.check().consistent(), () -> reconciliation.lastResult().drifts().toString());
        assertTrue(reconciliation.check(false).consistent(), () -> reconciliation.lastResult().drifts().toString());
    }

    @Test
    void rerunningACompletedDateIsANoOp() {
        long savings = account("SAVINGS", "2000.00");
        LocalDate thursday = LocalDate.of(2026, 4, 30); // last business day of April: posts interest
        close(thursday);
        assertBalance("2000.20", savings);
        BigDecimal after = balance(savings);
        int postings = count("SELECT COUNT(*) FROM accounts_service.account_postings WHERE account_id = ?", savings);
        int entries = count("SELECT COUNT(*) FROM accounts_service.journal_entries");

        var again = close(thursday);

        assertTrue(again.alreadyCompleted());
        assertEquals("COMPLETED", again.status());
        assertEquals(0, after.compareTo(balance(savings)));
        assertEquals(postings, count("SELECT COUNT(*) FROM accounts_service.account_postings WHERE account_id = ?", savings));
        assertEquals(entries, count("SELECT COUNT(*) FROM accounts_service.journal_entries"));
    }

    @Test
    void midMonthCloseAccruesButDoesNotPostOrCharge() {
        long savings = account("SAVINGS", "1000.00");
        long checking = account("CHECKING", "100.00");
        LocalDate thursday = LocalDate.of(2026, 1, 29);

        close(thursday);

        assertBalance("1000.00", savings);
        assertBalance("100.00", checking);
        assertEquals(1, count("SELECT days FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?", savings, thursday));
        assertEquals(1, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ? AND posted_entry_id IS NULL", savings));
        assertEquals(1, count("SELECT COUNT(*) FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?", checking, thursday));
    }

    @Test
    void inactiveAccountsEarnNothingAndAccountsOpenedLaterAreSkipped() {
        long frozen = account("SAVINGS", "1000.00");
        jdbc.update("UPDATE accounts_service.accounts SET status = 'FROZEN' WHERE id = ?", frozen);
        long later = account("SAVINGS", "1000.00");
        jdbc.update("UPDATE accounts_service.accounts SET created_at = TIMESTAMP '2026-03-01 09:00:00' WHERE id = ?", later);
        LocalDate day = LocalDate.of(2026, 1, 28);

        close(day);

        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ?", frozen));
        assertEquals("FROZEN", jdbc.queryForObject(
                "SELECT status FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?",
                String.class, frozen, day));
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.account_eod_snapshots WHERE account_id = ?", later));
    }

    @Test
    void accountFrozenAfterAccruingStillReceivesItsInterestAtMonthEnd() {
        long savings = account("SAVINGS", "3650.00");
        close(LocalDate.of(2026, 5, 28)); // accrues 3650 * 3.65% / 365 = 0.365
        jdbc.update("UPDATE accounts_service.accounts SET status = 'FROZEN' WHERE id = ?", savings);

        close(LocalDate.of(2026, 5, 29)); // month end: frozen accounts accrue nothing new but are paid what accrued

        assertBalance("3650.36", savings);
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ? AND posted_entry_id IS NULL", savings));
        assertEquals(0, new BigDecimal("0.00500000").compareTo(jdbc.queryForObject(
                "SELECT residue FROM accounts_service.interest_carry WHERE account_id = ?", BigDecimal.class, savings)));
        assertTrue(reconciliation.check().drifts().stream().noneMatch(d -> d.accountId() == savings));
    }

    @Test
    void interestAndFeesFollowTheCurrencyScale() {
        long yen = account("SAVINGS", "100001.00", "JPY");
        LocalDate tuesday = LocalDate.of(2026, 6, 30);

        close(tuesday); // 100001 * 3.65% / 365 = 10.0001 for one day

        assertBalance("100011.00", yen);
        assertEquals(0, new BigDecimal("0.00010000").compareTo(jdbc.queryForObject(
                "SELECT residue FROM accounts_service.interest_carry WHERE account_id = ?", BigDecimal.class, yen)));
    }

    @Test
    void failedAccountIsRecordedTheRunContinuesAndTheRetryFinishesIt() {
        long first = account("SAVINGS", "1000.00");
        long second = account("SAVINGS", "2000.00");
        LocalDate friday = LocalDate.of(2026, 2, 27);
        doThrow(new IllegalStateException("simulated crash")).when(reservations).applySystemPosting(
                argThat(account -> account != null && account.getId().equals(second)), any(), any(), eq("INTEREST"),
                any(), any(), any());

        var partial = close(friday);

        assertEquals("COMPLETED_WITH_EXCEPTIONS", partial.status());
        assertEquals(1, partial.exceptions());
        assertEquals("simulated crash", jdbc.queryForObject(
                "SELECT error FROM accounts_service.eod_exceptions WHERE business_date = ? AND account_id = ?",
                String.class, friday, second));
        // The first account committed; the failed one rolled back completely.
        assertBalance("1000.30", first);
        assertBalance("2000.00", second);
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ?", second));

        Mockito.reset(reservations);
        var resumed = close(friday);

        assertEquals("COMPLETED", resumed.status());
        assertFalse(resumed.alreadyCompleted());
        assertEquals(0, resumed.exceptions());
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.eod_exceptions WHERE business_date = ?", friday));
        assertBalance("1000.30", first);
        assertBalance("2000.60", second);
        assertEquals(1, count("SELECT COUNT(*) FROM accounts_service.account_postings WHERE account_id = ? AND source = 'INTEREST'", first));
        assertEquals(1, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?", first, friday));
        assertEquals(1, count("SELECT COUNT(*) FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?", second, friday));
        assertTrue(reconciliation.check().consistent());
    }

    @Test
    void runWithAnExpiredLeaseIsResumedAndALiveLeaseIsRespected() {
        LocalDate thursday = LocalDate.of(2026, 3, 12);
        OffsetDateTime now = OffsetDateTime.ofInstant(CLOSING, ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO accounts_service.eod_runs (business_date, status, claim_token, claimed_until, started_at)
                VALUES (?, 'RUNNING', ?, ?, ?)
                """, thursday, UUID.randomUUID(), now.plusMinutes(5), now.minusMinutes(1));
        NOW.set(CLOSING);
        assertThrows(EodService.RunInProgressException.class, () -> eod.closeBusinessDate(thursday));

        // The worker that held the claim died; once its lease lapses another worker takes over.
        jdbc.update("UPDATE accounts_service.eod_runs SET claimed_until = ? WHERE business_date = ?",
                now.minusMinutes(1), thursday);
        long savings = account("SAVINGS", "1000.00");
        // Partial work from the dead worker: this account's accrual was written already.
        jdbc.update("""
                INSERT INTO accounts_service.interest_accruals (account_id, business_date, days, principal, annual_rate, amount)
                VALUES (?, ?, 1, 1000.00, 0.0365, 0.10000000)
                """, savings, thursday);

        var run = close(thursday);

        assertEquals("COMPLETED", run.status());
        assertEquals(1, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?", savings, thursday));
        assertEquals(1, count("SELECT COUNT(*) FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?", savings, thursday));
    }

    @Test
    void rejectsNonBusinessDatesAndDatesBeforeTheirCutoff() {
        NOW.set(CLOSING);
        assertThrows(IllegalArgumentException.class, () -> eod.closeBusinessDate(LocalDate.of(2026, 1, 31))); // Saturday
        assertThrows(EodService.TooEarlyException.class, () -> eod.closeBusinessDate(LocalDate.of(2027, 1, 4)));
        // The same day is closable only from its cutoff (23:00) onwards.
        NOW.set(Instant.parse("2026-12-31T22:59:00Z"));
        assertThrows(EodService.TooEarlyException.class, () -> eod.closeBusinessDate(LocalDate.of(2026, 12, 31)));
        assertTrue(eod.find(LocalDate.of(2026, 1, 31)).isEmpty());
        assertTrue(eod.find(LocalDate.of(2026, 12, 31)).isEmpty());
    }
}
