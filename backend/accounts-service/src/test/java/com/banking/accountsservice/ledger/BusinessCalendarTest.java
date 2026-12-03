package com.banking.accountsservice.ledger;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class BusinessCalendarTest {
    private static BusinessCalendar calendar(LocalDate... holidays) {
        return new BusinessCalendar(new EodProperties(false, "0 0 0 * * *", ZoneId.of("UTC"), LocalTime.of(23, 0),
                Set.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), List.of(holidays), Map.of(), Map.of(), 300));
    }

    @Test
    void weekendsAndHolidaysAreNotBusinessDays() {
        var calendar = calendar(LocalDate.of(2026, 1, 1));
        assertFalse(calendar.isBusinessDay(LocalDate.of(2026, 1, 3))); // Saturday
        assertFalse(calendar.isBusinessDay(LocalDate.of(2026, 1, 4))); // Sunday
        assertFalse(calendar.isBusinessDay(LocalDate.of(2026, 1, 1))); // holiday (Thursday)
        assertTrue(calendar.isBusinessDay(LocalDate.of(2026, 1, 2)));
    }

    @Test
    void fridayCloseCoversTheWeekend() {
        var calendar = calendar();
        assertEquals(LocalDate.of(2026, 2, 2), calendar.nextBusinessDay(LocalDate.of(2026, 1, 30)));
        assertEquals(3, calendar.daysCovered(LocalDate.of(2026, 1, 30)));
        assertEquals(1, calendar.daysCovered(LocalDate.of(2026, 1, 28)));
    }

    @Test
    void holidayExtendsTheCoveredSpan() {
        var calendar = calendar(LocalDate.of(2026, 2, 2)); // Monday holiday
        assertEquals(4, calendar.daysCovered(LocalDate.of(2026, 1, 30)));
        assertEquals(LocalDate.of(2026, 2, 3), calendar.nextBusinessDay(LocalDate.of(2026, 1, 30)));
    }

    @Test
    void monthEndIsTheLastBusinessDayOfTheMonth() {
        var calendar = calendar();
        assertTrue(calendar.isMonthEnd(LocalDate.of(2026, 1, 30)));   // Friday; Jan 31 is a Saturday
        assertFalse(calendar.isMonthEnd(LocalDate.of(2026, 1, 29)));
        assertTrue(calendar.isMonthEnd(LocalDate.of(2026, 12, 31)));  // Thursday, next business day is in January
        assertFalse(calendar.isMonthEnd(LocalDate.of(2026, 2, 2)));
    }

    @Test
    void onOrBeforeWalksBackToABusinessDay() {
        var calendar = calendar();
        assertEquals(LocalDate.of(2026, 1, 30), calendar.onOrBefore(LocalDate.of(2026, 2, 1)));
        assertEquals(LocalDate.of(2026, 2, 2), calendar.onOrBefore(LocalDate.of(2026, 2, 2)));
    }

    @Test
    void postingsAfterTheCutoffOrOnNonBusinessDaysBelongToTheNextBusinessDay() {
        var calendar = calendar(LocalDate.of(2026, 2, 3)); // Tuesday holiday
        // Friday 30 January: before and after the 23:00 cutoff.
        assertEquals(LocalDate.of(2026, 1, 30), calendar.openBusinessDate(Instant.parse("2026-01-30T22:59:59Z")));
        assertEquals(LocalDate.of(2026, 2, 2), calendar.openBusinessDate(Instant.parse("2026-01-30T23:00:00Z")));
        // Saturday and Sunday roll to Monday; Monday after cutoff skips the Tuesday holiday.
        assertEquals(LocalDate.of(2026, 2, 2), calendar.openBusinessDate(Instant.parse("2026-01-31T10:00:00Z")));
        assertEquals(LocalDate.of(2026, 2, 4), calendar.openBusinessDate(Instant.parse("2026-02-02T23:30:00Z")));
    }

    @Test
    void cutoffIsInTheLedgerZone() {
        var props = new EodProperties(false, "x", ZoneId.of("Australia/Sydney"), LocalTime.of(17, 0),
                Set.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), List.of(), Map.of(), Map.of(), 300);
        var calendar = new BusinessCalendar(props);
        // 17:00 AEDT (UTC+11) on Friday 30 January is 06:00Z.
        assertEquals(Instant.parse("2026-01-30T06:00:00Z"), calendar.cutoff(LocalDate.of(2026, 1, 30)));
        assertEquals(LocalDate.of(2026, 1, 30), calendar.openBusinessDate(Instant.parse("2026-01-30T05:59:00Z")));
        assertEquals(LocalDate.of(2026, 2, 2), calendar.openBusinessDate(Instant.parse("2026-01-30T06:00:00Z")));
    }

    @Test
    void latestClosableIsTheNewestDateWhoseCutoffHasPassed() {
        var calendar = calendar();
        assertEquals(LocalDate.of(2026, 1, 29), calendar.latestClosable(Instant.parse("2026-01-30T22:00:00Z")));
        assertEquals(LocalDate.of(2026, 1, 30), calendar.latestClosable(Instant.parse("2026-01-30T23:00:00Z")));
        assertEquals(LocalDate.of(2026, 1, 30), calendar.latestClosable(Instant.parse("2026-02-01T12:00:00Z")));
    }

    @Test
    void propertiesValidateConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new EodProperties(false, "x", ZoneId.of("UTC"), LocalTime.of(23, 0),
                Set.of(DayOfWeek.values()), List.of(), Map.of(), Map.of(), 300));
        assertThrows(IllegalArgumentException.class, () -> new EodProperties(false, "x", ZoneId.of("UTC"), LocalTime.of(23, 0),
                Set.of(), List.of(), Map.of("SAVINGS", new BigDecimal("2.5")), Map.of(), 300));
        assertThrows(IllegalArgumentException.class, () -> new EodProperties(false, "x", ZoneId.of("UTC"), LocalTime.of(23, 0),
                Set.of(), List.of(), Map.of(), Map.of("CHECKING", new BigDecimal("-1")), 300));
    }
}
