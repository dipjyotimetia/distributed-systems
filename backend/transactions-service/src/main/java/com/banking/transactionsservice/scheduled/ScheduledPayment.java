package com.banking.transactionsservice.scheduled;

import com.banking.transactionsservice.entity.Transaction.PaymentRail;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A payment to a saved payee on a future date, once or repeating.
 *
 * @param occurrences how many dates have been dealt with; with {@code startDate} it gives the next one
 * @param nextDate    null once the schedule is finished or cancelled
 * @param lastRun     the newest attempt, or null before the first
 */
public record ScheduledPayment(UUID id, long userId, long fromAccountId, UUID payeeId, PaymentRail rail,
                               String payeeName, String payeeDestination, BigDecimal amount, String reference,
                               Frequency frequency, LocalDate startDate, LocalDate endDate, int occurrences,
                               LocalDate nextDate, Status status, int attempts, Instant createdAt, Run lastRun) {

    public enum Status { ACTIVE, FINISHED, CANCELLED }

    public enum Outcome { PAID, UNDER_REVIEW, FAILED }

    public record Run(LocalDate date, Outcome outcome, Long transactionId, String failureCode, String failureDetail) {}

    public enum Frequency {
        ONCE, WEEKLY, FORTNIGHTLY, MONTHLY, QUARTERLY;

        /**
         * The date after {@code count} earlier ones, or null for a one-off. Months are counted from the start, so a
         * payment on the 31st falls on the last day of a shorter month and returns to the 31st afterwards.
         */
        LocalDate after(LocalDate start, int count) {
            return switch (this) {
                case ONCE -> count == 0 ? start : null;
                case WEEKLY -> start.plusWeeks(count);
                case FORTNIGHTLY -> start.plusWeeks(2L * count);
                case MONTHLY -> start.plusMonths(count);
                case QUARTERLY -> start.plusMonths(3L * count);
            };
        }
    }

    /** The date that follows the current one, or null when that is past the end date. */
    LocalDate following() {
        LocalDate date = frequency.after(startDate, occurrences + 1);
        return date == null || (endDate != null && date.isAfter(endDate)) ? null : date;
    }

    /** One key per due date, so however often a date is retried it is paid at most once. */
    String idempotencyKey() {
        return "scheduled:" + id + ":" + nextDate;
    }
}
