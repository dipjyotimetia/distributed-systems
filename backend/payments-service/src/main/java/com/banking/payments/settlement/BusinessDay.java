package com.banking.payments.settlement;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.*;

/**
 * Settlement calendar: business days are Monday to Friday in {@code zone}, each closing at {@code cutoff}.
 * Public holidays are not modelled. Activity after Friday's cutoff or at the weekend belongs to Monday.
 */
@Component
public record BusinessDay(ZoneId zone, LocalTime cutoff) {
    @org.springframework.beans.factory.annotation.Autowired
    public BusinessDay(@Value("${SETTLEMENT_ZONE:Australia/Sydney}") String zone,
                       @Value("${SETTLEMENT_CUTOFF:17:00}") String cutoff) {
        this(ZoneId.of(zone), LocalTime.parse(cutoff));
    }

    public static boolean isBusinessDay(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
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
