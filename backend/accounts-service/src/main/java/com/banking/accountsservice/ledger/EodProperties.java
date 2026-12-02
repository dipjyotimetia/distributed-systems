package com.banking.accountsservice.ledger;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * End-of-day configuration ({@code ledger.eod.*}).
 *
 * @param enabled      turns the scheduled close on; the admin endpoint works regardless
 * @param cron         Spring cron expression for the scheduled close
 * @param zone         time zone that defines "today" and the business date
 * @param cutoffTime  end of the business day in {@code zone}: postings made at or after it (or on a non-business
 *                    day) belong to the next business day, and a date cannot be closed before its cutoff
 * @param weekend      non-business days of the week
 * @param holidays     additional non-business dates
 * @param interestRates annual interest rate per account type (0.025 = 2.5%); absent types earn nothing
 * @param monthlyFees  monthly maintenance fee per account type; absent types pay nothing
 * @param leaseSeconds how long a run claim is held before another worker may resume a crashed run
 */
@ConfigurationProperties("ledger.eod")
public record EodProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("0 30 23 * * *") String cron,
        @DefaultValue("UTC") ZoneId zone,
        @DefaultValue("23:00") LocalTime cutoffTime,
        @DefaultValue({"SATURDAY", "SUNDAY"}) Set<DayOfWeek> weekend,
        List<LocalDate> holidays,
        Map<String, BigDecimal> interestRates,
        Map<String, BigDecimal> monthlyFees,
        @DefaultValue("300") long leaseSeconds) {

    public EodProperties {
        if (cutoffTime == null) {
            cutoffTime = LocalTime.of(23, 0);
        }
        weekend = weekend == null ? Set.of() : Set.copyOf(weekend);
        holidays = holidays == null ? List.of() : List.copyOf(holidays);
        interestRates = interestRates == null ? Map.of() : Map.copyOf(interestRates);
        monthlyFees = monthlyFees == null ? Map.of() : Map.copyOf(monthlyFees);
        if (weekend.size() >= 7) {
            throw new IllegalArgumentException("ledger.eod.weekend must leave at least one business day");
        }
        if (leaseSeconds < 1) {
            throw new IllegalArgumentException("ledger.eod.lease-seconds must be positive");
        }
        interestRates.forEach((type, rate) -> {
            if (rate.signum() < 0 || rate.compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("Interest rate for " + type + " must be between 0 and 1");
            }
        });
        monthlyFees.forEach((type, fee) -> {
            if (fee.signum() < 0) {
                throw new IllegalArgumentException("Monthly fee for " + type + " must not be negative");
            }
        });
    }

    public static EodProperties defaults() {
        return new EodProperties(false, "0 30 23 * * *", ZoneId.of("UTC"),
                LocalTime.of(23, 0), Set.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), List.of(), Map.of(), Map.of(), 300);
    }

    public BigDecimal interestRate(String accountType) {
        return interestRates.getOrDefault(accountType, BigDecimal.ZERO);
    }

    public BigDecimal monthlyFee(String accountType) {
        return monthlyFees.getOrDefault(accountType, BigDecimal.ZERO);
    }
}
