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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * End-of-day behaviour on the in-memory profile: accrual, month-end posting, fee, snapshot, idempotency and
 * crash recovery. Rates: SAVINGS 3.65% (0.10 per 1000 per day), INVESTMENT 1% (from application.yml),
 * CHECKING fee 5.00. 2026-01-30 and 2026-02-27 are Fridays and the last business days of their months.
 */
@SpringBootTest(properties = {
        "ledger.test.context=eod-it",
        "ledger.eod.interest-rates.SAVINGS=0.0365",
        "ledger.eod.monthly-fees.CHECKING=5.00"})
@ActiveProfiles("test")
@Import(EodServiceTest.FixedClock.class)
class EodServiceTest {
    private static final AtomicLong USERS = new AtomicLong(920_000);

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        Clock testClock() {
            return Clock.fixed(Instant.parse("2026-12-31T12:00:00Z"), ZoneId.of("UTC"));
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
        Mockito.reset(reservations);
    }

    private long account(String type, String balance) {
        var request = new AccountCreateRequest();
        request.setAccountType(type);
        request.setInitialBalance(new BigDecimal(balance));
        long id = accounts.createAccount(request, owner).getId();
        // Accounts exist before the business dates under test.
        jdbc.update("UPDATE accounts_service.accounts SET created_at = TIMESTAMP '2026-01-01 00:00:00' WHERE id = ?", id);
        return id;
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

    @Test
    void monthEndCloseAccruesPostsInterestChargesFeeAndSnapshots() {
        long savings = account("SAVINGS", "1000.00");
        long investment = account("INVESTMENT", "500.00");
        long checking = account("CHECKING", "100.00");
        long poor = account("CHECKING", "3.00");
        LocalDate friday = LocalDate.of(2026, 1, 30);

        var run = eod.closeBusinessDate(friday);

        assertEquals("COMPLETED", run.status());
        assertFalse(run.alreadyCompleted());
        // Friday's close covers Friday, Saturday and Sunday: 1000 * 3.65% * 3 / 365 = 0.30.
        assertEquals(0, new BigDecimal("0.30000000").compareTo(jdbc.queryForObject(
                "SELECT amount FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?",
                BigDecimal.class, savings, friday)));
        assertEquals(3, count("SELECT days FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?", savings, friday));
        assertBalance("1000.30", savings);
        assertBalance("500.04", investment);   // 500 * 1% * 3 / 365 = 0.0411
        assertBalance("95.00", checking);      // fee, no interest on CHECKING
        assertBalance("0.00", poor);           // fee capped at the available balance
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ?", checking));

        // Accruals are marked as posted and the interest has its own balanced journal.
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
        assertEquals(friday, jdbc.queryForObject("""
                SELECT business_date FROM accounts_service.journal_entries e
                WHERE e.source = 'INTEREST' AND e.id IN (SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ?)
                """, LocalDate.class, savings));

        // The snapshot is taken after posting, so it carries the post-interest balance.
        assertEquals(0, new BigDecimal("1000.30").compareTo(jdbc.queryForObject(
                "SELECT balance FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?",
                BigDecimal.class, savings, friday)));
        assertEquals("CHECKING", jdbc.queryForObject(
                "SELECT account_type FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?",
                String.class, checking, friday));

        assertTrue(reconciliation.check().consistent(), () -> reconciliation.lastResult().drifts().toString());
    }

    @Test
    void rerunningACompletedDateIsANoOp() {
        long savings = account("SAVINGS", "2000.00");
        LocalDate thursday = LocalDate.of(2026, 4, 30); // last business day of April: posts interest
        eod.closeBusinessDate(thursday);
        assertBalance("2000.20", savings);
        BigDecimal after = balance(savings);
        int postings = count("SELECT COUNT(*) FROM accounts_service.account_postings WHERE account_id = ?", savings);
        int entries = count("SELECT COUNT(*) FROM accounts_service.journal_entries");

        var again = eod.closeBusinessDate(thursday);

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

        eod.closeBusinessDate(thursday);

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

        eod.closeBusinessDate(day);

        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ?", frozen));
        assertEquals("FROZEN", jdbc.queryForObject(
                "SELECT status FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?",
                String.class, frozen, day));
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.account_eod_snapshots WHERE account_id = ?", later));
    }

    @Test
    void crashedRunResumesWithoutDoublePosting() {
        long first = account("SAVINGS", "1000.00");
        long second = account("SAVINGS", "2000.00");
        LocalDate friday = LocalDate.of(2026, 2, 27);
        doThrow(new IllegalStateException("simulated crash")).when(reservations).applySystemPosting(
                argThat(account -> account != null && account.getId().equals(second)), any(), any(), eq("INTEREST"),
                any(), any(), any());

        var failure = assertThrows(IllegalStateException.class, () -> eod.closeBusinessDate(friday));
        assertEquals("simulated crash", failure.getMessage());
        assertEquals("FAILED", eod.find(friday).orElseThrow().status());
        // The first account committed before the crash; the second rolled back completely.
        assertBalance("1000.30", first);
        assertBalance("2000.00", second);
        assertEquals(0, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ?", second));

        Mockito.reset(reservations);
        var resumed = eod.closeBusinessDate(friday);

        assertEquals("COMPLETED", resumed.status());
        assertFalse(resumed.alreadyCompleted());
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
        OffsetDateTime now = OffsetDateTime.of(2026, 12, 31, 12, 0, 0, 0, ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO accounts_service.eod_runs (business_date, status, claim_token, claimed_until, started_at)
                VALUES (?, 'RUNNING', ?, ?, ?)
                """, thursday, UUID.randomUUID(), now.plusMinutes(5), now.minusMinutes(1));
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

        var run = eod.closeBusinessDate(thursday);

        assertEquals("COMPLETED", run.status());
        assertEquals(1, count("SELECT COUNT(*) FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?", savings, thursday));
        assertEquals(1, count("SELECT COUNT(*) FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?", savings, thursday));
    }

    @Test
    void rejectsNonBusinessAndFutureDates() {
        assertThrows(IllegalArgumentException.class, () -> eod.closeBusinessDate(LocalDate.of(2026, 1, 31))); // Saturday
        assertThrows(IllegalArgumentException.class, () -> eod.closeBusinessDate(LocalDate.of(2027, 1, 4)));  // future
        assertTrue(eod.find(LocalDate.of(2026, 1, 31)).isEmpty());
    }
}
