package com.banking.accountsservice.ledger;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class BusinessCalendarTest {
    private static BusinessCalendar calendar(LocalDate... holidays) {
        return new BusinessCalendar(new EodProperties(false, "0 0 0 * * *", ZoneId.of("UTC"),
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
    void propertiesValidateConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new EodProperties(false, "x", ZoneId.of("UTC"),
                Set.of(DayOfWeek.values()), List.of(), Map.of(), Map.of(), 300));
        assertThrows(IllegalArgumentException.class, () -> new EodProperties(false, "x", ZoneId.of("UTC"),
                Set.of(), List.of(), Map.of("SAVINGS", new BigDecimal("2.5")), Map.of(), 300));
        assertThrows(IllegalArgumentException.class, () -> new EodProperties(false, "x", ZoneId.of("UTC"),
                Set.of(), List.of(), Map.of(), Map.of("CHECKING", new BigDecimal("-1")), 300));
    }
}
