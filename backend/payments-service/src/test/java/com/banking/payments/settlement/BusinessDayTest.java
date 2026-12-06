package com.banking.payments.settlement;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BusinessDayTest {
    private final BusinessDay calendar = new BusinessDay(ZoneOffset.UTC, LocalTime.of(17, 0));
    // 2026-12-04 is a Friday.
    private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 4);
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 7);

    private static Instant at(LocalDate date, int hour) {
        return date.atTime(hour, 0).toInstant(ZoneOffset.UTC);
    }

    @Test
    void weekendsAreNotBusinessDays() {
        assertTrue(calendar.isBusinessDay(FRIDAY));
        assertFalse(calendar.isBusinessDay(FRIDAY.plusDays(1)));
        assertFalse(calendar.isBusinessDay(FRIDAY.plusDays(2)));
        assertEquals(MONDAY, calendar.next(FRIDAY));
        assertEquals(FRIDAY, calendar.previous(MONDAY));
    }

    @Test
    void latestClosedSkipsTheWeekend() {
        assertEquals(FRIDAY.minusDays(1), calendar.latestClosed(at(FRIDAY, 16)));
        assertEquals(FRIDAY, calendar.latestClosed(at(FRIDAY, 17)));
        assertEquals(FRIDAY, calendar.latestClosed(at(FRIDAY.plusDays(1), 18)));
        assertEquals(FRIDAY, calendar.latestClosed(at(MONDAY, 9)));
        assertEquals(MONDAY, calendar.latestClosed(at(MONDAY, 17)));
    }

    @Test
    void settlementAfterFridayCutoffOrAtTheWeekendIsDatedMonday() {
        assertEquals(FRIDAY, calendar.settlementDate(at(FRIDAY, 16)));
        assertEquals(MONDAY, calendar.settlementDate(at(FRIDAY, 17)));
        assertEquals(MONDAY, calendar.settlementDate(at(FRIDAY.plusDays(1), 12)));
        assertEquals(MONDAY, calendar.settlementDate(at(FRIDAY.plusDays(2), 23)));
        assertEquals(MONDAY.plusDays(1), calendar.settlementDate(at(MONDAY, 17)));
    }

    @Test
    void configuredDaysReplaceTheWeekdayDefault() {
        var everyDay = new BusinessDay(ZoneOffset.UTC, LocalTime.of(17, 0),
                BusinessDay.parseDays("monday,tuesday,wednesday,thursday,friday,saturday,sunday"));
        LocalDate saturday = FRIDAY.plusDays(1);
        assertTrue(everyDay.isBusinessDay(saturday));
        assertEquals(saturday, everyDay.next(FRIDAY));
        assertEquals(saturday, everyDay.latestClosed(at(saturday, 18)));
    }
}
