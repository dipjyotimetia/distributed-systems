package com.banking.payments.settlement;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * Settlement calendar: business days are {@code days} (Monday to Friday unless {@code SETTLEMENT_WEEKDAYS}
 * says otherwise) in {@code zone}, each closing at {@code cutoff}. Public holidays are not modelled.
 * Activity after the last business day's cutoff belongs to the next business day (by default, after
 * Friday's cutoff or at the weekend it belongs to Monday).
 */
@Component
public record BusinessDay(ZoneId zone, LocalTime cutoff, Set<DayOfWeek> days) {
    public static final Set<DayOfWeek> WEEKDAYS = Collections.unmodifiableSet(
            EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY));

    public BusinessDay {
        if (days == null || days.isEmpty()) throw new IllegalArgumentException("At least one business day is required");
        days = Collections.unmodifiableSet(EnumSet.copyOf(days));
    }

    public BusinessDay(ZoneId zone, LocalTime cutoff) {
        this(zone, cutoff, WEEKDAYS);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BusinessDay(@Value("${SETTLEMENT_ZONE:Australia/Sydney}") String zone,
                       @Value("${SETTLEMENT_CUTOFF:17:00}") String cutoff,
                       @Value("${SETTLEMENT_WEEKDAYS:MONDAY,TUESDAY,WEDNESDAY,THURSDAY,FRIDAY}") String days) {
        this(ZoneId.of(zone), LocalTime.parse(cutoff), parseDays(days));
    }

    static Set<DayOfWeek> parseDays(String value) {
        EnumSet<DayOfWeek> parsed = EnumSet.noneOf(DayOfWeek.class);
        for (String day : value.split(",")) {
            if (!day.isBlank()) parsed.add(DayOfWeek.valueOf(day.trim().toUpperCase(java.util.Locale.ROOT)));
        }
        return parsed;
    }

    public boolean isBusinessDay(LocalDate date) {
        return days.contains(date.getDayOfWeek());
    }

    /** The first business day strictly after {@code date}. */
    public LocalDate next(LocalDate date) {
        LocalDate candidate = date.plusDays(1);
        while (!isBusinessDay(candidate)) candidate = candidate.plusDays(1);
        return candidate;
    }

    /** The last business day strictly before {@code date}. */
    public LocalDate previous(LocalDate date) {
        LocalDate candidate = date.minusDays(1);
        while (!isBusinessDay(candidate)) candidate = candidate.minusDays(1);
        return candidate;
    }

    /** The latest business day whose cutoff is at or before {@code instant}. */
    public LocalDate latestClosed(Instant instant) {
        LocalDate local = instant.atZone(zone).toLocalDate();
        return isBusinessDay(local) && !instant.isBefore(end(local)) ? local : previous(local);
    }

    /** The open business day that {@code instant} settles in: the first business day closing after it. */
    public LocalDate settlementDate(Instant instant) {
        return next(latestClosed(instant));
    }

    public Instant end(LocalDate date) {
        return date.atTime(cutoff).atZone(zone).toInstant();
    }
}
