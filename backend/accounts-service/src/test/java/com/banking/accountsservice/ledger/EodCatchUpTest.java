package com.banking.accountsservice.ledger;

import com.banking.accountsservice.dto.AccountCreateRequest;
import com.banking.accountsservice.service.AccountService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * closePending walks forward over business days only (skipping weekends and holidays), and each day accrues on
 * the balance as of its own cutoff, however late the catch-up runs. Cutoff is 23:00 UTC. Thursday 4 June 2026
 * is a holiday; SAVINGS earns 3.65% (0.10 per 1000 per day).
 */
@SpringBootTest(properties = {
        "ledger.test.context=eod-catch-up-it",
        "ledger.eod.holidays=2026-06-04",
        "ledger.eod.interest-rates.SAVINGS=0.0365"})
@ActiveProfiles("test")
@Import(EodCatchUpTest.MovableClock.class)
class EodCatchUpTest {
    static final AtomicReference<Instant> NOW = new AtomicReference<>(Instant.parse("2026-06-01T00:00:00Z"));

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
    @Autowired private JdbcTemplate jdbc;

    private static void at(String instant) {
        NOW.set(Instant.parse(instant));
    }

    @Test
    void eachMissedDayAccruesOnItsOwnHistoricalBalance() {
        at("2026-06-02T10:00:00Z"); // Tuesday
        var request = new AccountCreateRequest();
        request.setAccountType("SAVINGS");
        request.setInitialBalance(new BigDecimal("3650.00"));
        long id = accounts.createAccount(request, 930_001L).getId();
        jdbc.update("UPDATE accounts_service.accounts SET created_at = TIMESTAMP '2026-06-01 00:00:00' WHERE id = ?", id);

        // Before Tuesday's cutoff only Monday is closable (the first run starts at the latest closable date);
        // Tuesday itself is refused, and closes normally after its cutoff.
        at("2026-06-02T22:59:00Z");
        assertEquals(List.of(LocalDate.of(2026, 6, 1)), dates(eod.closePending()));
        assertThrows(EodService.TooEarlyException.class, () -> eod.closeBusinessDate(LocalDate.of(2026, 6, 2)));
        at("2026-06-02T23:30:00Z");
        assertEquals(List.of(LocalDate.of(2026, 6, 2)), dates(eod.closePending()));

        // Then the service stops closing for two days while money moves.
        at("2026-06-03T10:00:00Z");
        accounts.updateBalance(id, new BigDecimal("7300.00"), 930_001L);   // Wednesday, before the cutoff
        at("2026-06-03T23:30:00Z");
        accounts.updateBalance(id, new BigDecimal("1000.00"), 930_001L);   // after Wednesday's cutoff: belongs to Friday
        assertEquals(LocalDate.of(2026, 6, 5), jdbc.queryForObject("""
                SELECT MAX(business_date) FROM accounts_service.journal_entries
                WHERE id IN (SELECT entry_id FROM accounts_service.journal_lines WHERE customer_account_id = ?)
                """, LocalDate.class, id));

        // Friday night: catch-up closes Wednesday and Friday (Thursday is a holiday).
        at("2026-06-05T23:30:00Z");
        var runs = eod.closePending();
        assertEquals(List.of(LocalDate.of(2026, 6, 3), LocalDate.of(2026, 6, 5)), dates(runs));
        assertTrue(eod.find(LocalDate.of(2026, 6, 4)).isEmpty());

        // Tuesday: 3650 for 1 day (Wednesday is the next business day).
        assertAccrual(id, "2026-06-02", 1, "3650.00", "0.36500000");
        // Wednesday: closed on Friday night, but accrues on Wednesday's 7300, not on today's 1000. The holiday
        // makes Wednesday's close cover Wednesday and Thursday.
        assertAccrual(id, "2026-06-03", 2, "7300.00", "1.46000000");
        // Friday: the post-cutoff withdrawal is part of Friday's business day; 3 days to Monday.
        assertAccrual(id, "2026-06-05", 3, "1000.00", "0.30000000");
        assertEquals(0, new BigDecimal("7300.00").compareTo(snapshot(id, "2026-06-03")));
        assertEquals(0, new BigDecimal("1000.00").compareTo(snapshot(id, "2026-06-05")));

        // Sunday: nothing new. Monday morning: Monday is not closable yet.
        at("2026-06-07T22:00:00Z");
        assertTrue(eod.closePending().isEmpty());
        at("2026-06-08T10:00:00Z");
        assertTrue(eod.closePending().isEmpty());
        at("2026-06-08T23:00:00Z");
        var monday = eod.closePending();
        assertEquals(List.of(LocalDate.of(2026, 6, 8)), dates(monday));
        assertFalse(monday.get(0).alreadyCompleted());
    }

    private void assertAccrual(long id, String date, int days, String principal, String amount) {
        var row = jdbc.queryForMap("""
                SELECT days, principal, amount FROM accounts_service.interest_accruals
                WHERE account_id = ? AND business_date = ?
                """, id, LocalDate.parse(date));
        assertEquals(days, ((Number) row.get("DAYS")).intValue(), date + " days");
        assertEquals(0, new BigDecimal(principal).compareTo((BigDecimal) row.get("PRINCIPAL")), date + " principal");
        assertEquals(0, new BigDecimal(amount).compareTo((BigDecimal) row.get("AMOUNT")), date + " amount");
    }

    private BigDecimal snapshot(long id, String date) {
        return jdbc.queryForObject("""
                SELECT balance FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?
                """, BigDecimal.class, id, LocalDate.parse(date));
    }

    private static List<LocalDate> dates(List<EodService.Run> runs) {
        return runs.stream().map(EodService.Run::businessDate).toList();
    }
}
