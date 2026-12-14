package com.banking.payments;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Moves warehoused payments whose requested execution date has arrived onto the workflow outbox.
 * The status change and the outbox row share one transaction, so a crash cannot start a payment
 * that is still SCHEDULED or leave a PENDING payment with no workflow.
 */
@Component
public class PaymentRelease {
    private final JdbcTemplate db;
    private final PaymentLifecycle lifecycle;

    public PaymentRelease(JdbcTemplate db, PaymentLifecycle lifecycle) {
        this.db = db;
        this.lifecycle = lifecycle;
    }

    @Transactional
    public int releaseDue(LocalDate today) {
        var due = db.query("""
                SELECT id FROM payments.payment
                WHERE status = 'SCHEDULED' AND requested_execution_date <= ?
                ORDER BY requested_execution_date, created_at, id
                LIMIT 20
                FOR UPDATE SKIP LOCKED
                """, (row, index) -> row.getObject("id", UUID.class), today);
        int released = 0;
        for (UUID id : due) {
            int changed = db.update("""
                    UPDATE payments.payment SET status = 'PENDING' WHERE id = ? AND status = 'SCHEDULED'
                    """, id);
            if (changed != 1) {
                continue;
            }
            lifecycle.append(id, "PENDING", "EXECUTION_DATE_REACHED");
            db.update("""
                    INSERT INTO payments.outbox (id, payment_id, destination, body)
                    VALUES (?, ?, 'WORKFLOW', ''::bytea)
                    """, UUID.randomUUID(), id);
            released++;
        }
        return released;
    }
}
