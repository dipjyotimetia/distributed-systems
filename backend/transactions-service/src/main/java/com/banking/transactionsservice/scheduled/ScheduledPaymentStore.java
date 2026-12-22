package com.banking.transactionsservice.scheduled;

import com.banking.transactionsservice.entity.Transaction.PaymentRail;
import com.banking.transactionsservice.scheduled.ScheduledPayment.Frequency;
import com.banking.transactionsservice.scheduled.ScheduledPayment.Outcome;
import com.banking.transactionsservice.scheduled.ScheduledPayment.Run;
import com.banking.transactionsservice.scheduled.ScheduledPayment.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ScheduledPaymentStore {
    private static final String SELECT = """
            SELECT s.*, r.run_date, r.outcome, r.transaction_id, r.failure_code, r.failure_detail
            FROM transactions_service.scheduled_payments s
            LEFT JOIN transactions_service.scheduled_payment_runs r ON r.schedule_id = s.id
                AND r.run_date = (SELECT MAX(x.run_date) FROM transactions_service.scheduled_payment_runs x
                                  WHERE x.schedule_id = s.id)
            """;

    private final JdbcTemplate jdbc;

    public ScheduledPaymentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insert(ScheduledPayment payment, String idempotencyKey) {
        jdbc.update("""
                INSERT INTO transactions_service.scheduled_payments
                    (id, user_id, idempotency_key, from_account_id, payee_id, rail, payee_name, payee_destination,
                     amount, reference, frequency, start_date, end_date, next_date, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, payment.id(), payment.userId(), idempotencyKey, payment.fromAccountId(), payment.payeeId(),
                payment.rail().name(), payment.payeeName(), payment.payeeDestination(), payment.amount(),
                payment.reference(), payment.frequency().name(), payment.startDate(), payment.endDate(),
                payment.nextDate(), payment.status().name(), utc(payment.createdAt()));
    }

    /** Active ones first, by next date, then the finished and cancelled ones, newest first. */
    List<ScheduledPayment> list(long userId) {
        return jdbc.query(SELECT + """
                WHERE s.user_id = ?
                ORDER BY CASE s.status WHEN 'ACTIVE' THEN 0 ELSE 1 END, s.next_date, s.created_at DESC, s.id
                LIMIT 200
                """, ScheduledPaymentStore::map, userId);
    }

    Optional<ScheduledPayment> find(long userId, UUID id) {
        return jdbc.query(SELECT + "WHERE s.user_id = ? AND s.id = ?", ScheduledPaymentStore::map, userId, id)
                .stream().findFirst();
    }

    Optional<ScheduledPayment> findByKey(long userId, String idempotencyKey) {
        return jdbc.query(SELECT + "WHERE s.user_id = ? AND s.idempotency_key = ?", ScheduledPaymentStore::map,
                userId, idempotencyKey).stream().findFirst();
    }

    public boolean hasActive(long userId, UUID payeeId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM transactions_service.scheduled_payments
                WHERE user_id = ? AND payee_id = ? AND status = 'ACTIVE'
                """, Integer.class, userId, payeeId);
        return count != null && count > 0;
    }

    /** False when it is being paid at this moment, or is not active. */
    boolean cancel(long userId, UUID id, Instant now) {
        return jdbc.update("""
                UPDATE transactions_service.scheduled_payments SET status = 'CANCELLED', next_date = NULL
                WHERE user_id = ? AND id = ? AND status = 'ACTIVE' AND (claimed_until IS NULL OR claimed_until < ?
                    OR claim_token IS NULL)
                """, userId, id, utc(now)) == 1;
    }

    /** Takes the oldest due payment for this worker until {@code until}, or nothing when none is due. */
    Optional<ScheduledPayment> claim(LocalDate today, Instant now, Instant until, UUID token) {
        List<UUID> due = jdbc.queryForList("""
                SELECT id FROM transactions_service.scheduled_payments
                WHERE status = 'ACTIVE' AND next_date <= ? AND (claimed_until IS NULL OR claimed_until < ?)
                ORDER BY next_date, created_at, id LIMIT 5
                """, UUID.class, today, utc(now));
        for (UUID id : due) {
            // The condition repeats here, so of two workers that read the same row only one gets it.
            int claimed = jdbc.update("""
                    UPDATE transactions_service.scheduled_payments
                    SET claim_token = ?, claimed_until = ?, attempts = attempts + 1
                    WHERE id = ? AND status = 'ACTIVE' AND next_date <= ? AND (claimed_until IS NULL OR claimed_until < ?)
                    """, token, utc(until), id, today, utc(now));
            if (claimed == 1) {
                return jdbc.query(SELECT + "WHERE s.id = ?", ScheduledPaymentStore::map, id).stream().findFirst();
            }
        }
        return Optional.empty();
    }

    /** Leaves the date unsettled and lets it be claimed again from {@code retryAt}. */
    void retryLater(ScheduledPayment payment, UUID token, Instant retryAt) {
        jdbc.update("""
                UPDATE transactions_service.scheduled_payments SET claim_token = NULL, claimed_until = ?
                WHERE id = ? AND claim_token = ?
                """, utc(retryAt), payment.id(), token);
    }

    /** Records what happened on the due date and moves the schedule on, together. */
    @Transactional
    public void settle(ScheduledPayment payment, UUID token, Run run, Instant now) {
        LocalDate next = payment.following();
        int moved = jdbc.update("""
                UPDATE transactions_service.scheduled_payments
                SET occurrences = occurrences + 1, next_date = ?, status = ?, attempts = 0,
                    claim_token = NULL, claimed_until = NULL
                WHERE id = ? AND claim_token = ? AND next_date = ?
                """, next, (next == null ? Status.FINISHED : Status.ACTIVE).name(), payment.id(), token, payment.nextDate());
        if (moved != 1) {
            return; // the lease ran out and another worker has it; the payment key keeps the two from paying twice
        }
        jdbc.update("""
                INSERT INTO transactions_service.scheduled_payment_runs
                    (schedule_id, run_date, outcome, transaction_id, failure_code, failure_detail, recorded_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, payment.id(), run.date(), run.outcome().name(), run.transactionId(), run.failureCode(),
                run.failureDetail(), utc(now));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static ScheduledPayment map(ResultSet rs, int row) throws SQLException {
        LocalDate runDate = rs.getObject("run_date", LocalDate.class);
        Run run = runDate == null ? null : new Run(runDate, Outcome.valueOf(rs.getString("outcome")),
                rs.getObject("transaction_id", Long.class), rs.getString("failure_code"), rs.getString("failure_detail"));
        return new ScheduledPayment(rs.getObject("id", UUID.class), rs.getLong("user_id"), rs.getLong("from_account_id"),
                rs.getObject("payee_id", UUID.class), PaymentRail.valueOf(rs.getString("rail")), rs.getString("payee_name"),
                rs.getString("payee_destination"), rs.getBigDecimal("amount"), rs.getString("reference"),
                Frequency.valueOf(rs.getString("frequency")), rs.getObject("start_date", LocalDate.class),
                rs.getObject("end_date", LocalDate.class), rs.getInt("occurrences"),
                rs.getObject("next_date", LocalDate.class), Status.valueOf(rs.getString("status")), rs.getInt("attempts"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(), run);
    }
}
