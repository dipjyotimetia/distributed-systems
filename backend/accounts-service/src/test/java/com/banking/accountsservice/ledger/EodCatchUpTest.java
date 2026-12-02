package com.banking.accountsservice.ledger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** closePending walks forward over business days only, skipping weekends and configured holidays. */
@SpringBootTest(properties = {
        "ledger.test.context=eod-catch-up-it",
        "ledger.eod.holidays=2026-06-04"})
@ActiveProfiles("test")
@Import(EodCatchUpTest.MovableClock.class)
class EodCatchUpTest {
    static final AtomicReference<Instant> NOW = new AtomicReference<>();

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

    @Test
    void closesEveryOpenBusinessDayOnceAndSkipsHolidaysAndWeekends() {
        NOW.set(Instant.parse("2026-06-02T22:00:00Z")); // Tuesday, first ever run
        assertEquals(List.of(LocalDate.of(2026, 6, 2)), dates(eod.closePending()));

        NOW.set(Instant.parse("2026-06-05T22:00:00Z")); // Friday; Thursday 4 June is a holiday
        assertEquals(List.of(LocalDate.of(2026, 6, 3), LocalDate.of(2026, 6, 5)), dates(eod.closePending()));
        assertTrue(eod.find(LocalDate.of(2026, 6, 4)).isEmpty());

        NOW.set(Instant.parse("2026-06-07T22:00:00Z")); // Sunday: nothing new to close
        assertTrue(eod.closePending().isEmpty());

        NOW.set(Instant.parse("2026-06-08T22:00:00Z")); // Monday
        var monday = eod.closePending();
        assertEquals(List.of(LocalDate.of(2026, 6, 8)), dates(monday));
        assertFalse(monday.get(0).alreadyCompleted());
    }

    private static List<LocalDate> dates(List<EodService.Run> runs) {
        return runs.stream().map(EodService.Run::businessDate).toList();
    }
}
