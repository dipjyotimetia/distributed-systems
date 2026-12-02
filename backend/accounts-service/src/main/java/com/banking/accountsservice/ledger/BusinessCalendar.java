package com.banking.accountsservice.ledger;

import java.time.LocalDate;

/** Business days: every day except the configured weekend days and holidays. */
public class BusinessCalendar {
    private final EodProperties properties;

    public BusinessCalendar(EodProperties properties) {
        this.properties = properties;
    }

    public boolean isBusinessDay(LocalDate date) {
        return !properties.weekend().contains(date.getDayOfWeek()) && !properties.holidays().contains(date);
    }

    /** The first business day strictly after {@code date}. */
    public LocalDate nextBusinessDay(LocalDate date) {
        LocalDate next = date.plusDays(1);
        while (!isBusinessDay(next)) {
            next = next.plusDays(1);
        }
        return next;
    }

    /** The latest business day on or before {@code date}. */
    public LocalDate onOrBefore(LocalDate date) {
        LocalDate day = date;
        while (!isBusinessDay(day)) {
            day = day.minusDays(1);
        }
        return day;
    }

    /**
     * Calendar days covered by closing {@code date}: from the date itself up to, not including, the next
     * business day. A Friday close covers Friday, Saturday and Sunday.
     */
    public int daysCovered(LocalDate date) {
        return (int) java.time.temporal.ChronoUnit.DAYS.between(date, nextBusinessDay(date));
    }

    /** True when {@code date} is the last business day of its month (the next business day is in a later month). */
    public boolean isMonthEnd(LocalDate date) {
        return !java.time.YearMonth.from(nextBusinessDay(date)).equals(java.time.YearMonth.from(date));
    }
}
