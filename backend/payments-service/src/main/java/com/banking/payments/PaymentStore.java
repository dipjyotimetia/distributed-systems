package com.banking.payments;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Profile("!clearing & !payment-worker & !reconciliation")
@Repository
public class PaymentStore {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    public record Instruction(long accountId, String destination, long amountMinor, String remittanceInformation) {
        public Instruction(long accountId, String destination, long amountMinor) {
            this(accountId, destination, amountMinor, "");
        }

        public Instruction {
            remittanceInformation = normalizeRemittance(remittanceInformation);
        }

        /** ISO 20022 Ustrd is 0..n lines of up to 140 characters each. */
        public static final int MAX_REMITTANCE_LINE = 140;
        /** The stored text: up to ten full Ustrd lines joined with a space (10 x 140 + 9 separators). */
        public static final int MAX_REMITTANCE = 10 * MAX_REMITTANCE_LINE + 9;

        /** Unstructured remittance as stored (pain.001 Ustrd lines joined with a space). Blank means the payment has none. */
        public static String normalizeRemittance(String raw) {
            return remittanceText(raw, MAX_REMITTANCE, "Remittance information is too long");
        }

        /** One pain.001 Ustrd line, checked against the 140-character ISO limit after whitespace is collapsed. */
        public static String normalizeRemittanceLine(String raw) {
            return remittanceText(raw, MAX_REMITTANCE_LINE, "Remittance line is too long");
        }

        private static String remittanceText(String raw, int maxLength, String tooLong) {
            if (raw == null) return "";
            // Pretty-printed XML wraps text in newlines and tabs: any run of whitespace is one space.
            String text = WHITESPACE.matcher(raw).replaceAll(" ").trim();
            if (text.length() > maxLength) throw new IllegalArgumentException(tooLong);
            for (int i = 0; i < text.length(); ) {
                int point = text.codePointAt(i);
                if (point < 0x20 || point == 0x7f) throw new IllegalArgumentException("Remittance information has a control character");
                i += Character.charCount(point);
            }
            return text;
        }
    }

    public record Payment(UUID id, Instruction instruction, String status, String clearingReference,
                          OffsetDateTime createdAt, LocalDate settlementBusinessDate) {}

    private final JdbcTemplate db;
    private final PaymentLifecycle lifecycle;

    public PaymentStore(JdbcTemplate db, PaymentLifecycle lifecycle) {
        this.db = db;
        this.lifecycle = lifecycle;
    }

    public record Keyed(String key, Instruction instruction) {}

    /** Initiates every payment in one transaction: all are accepted or none is. */
    @Transactional
    public List<Payment> initiateAll(long customer, List<Keyed> payments) {
        return payments.stream().map(payment -> initiate(customer, payment.key(), payment.instruction())).toList();
    }

    @Transactional
    public Payment initiate(long customer, String key, Instruction instruction) {
        UUID id = UUID.randomUUID();
        int inserted = db.update("""
                INSERT INTO payments.payment
                    (id, customer_id, idempotency_key, account_id, destination, amount_minor, remittance_information, status, trace_parent)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', ?)
                ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                """, id, customer, key, instruction.accountId(), instruction.destination(), instruction.amountMinor(),
                instruction.remittanceInformation(), PaymentTracing.currentParent());
        if (inserted == 1) {
            lifecycle.append(id, "PENDING", "REQUEST_RECEIVED");
            db.update("""
                    INSERT INTO payments.outbox (id, payment_id, destination, body)
                    VALUES (?, ?, 'WORKFLOW', ''::bytea)
                    """, UUID.randomUUID(), id);
        }
        Payment stored = db.queryForObject("""
                SELECT * FROM payments.payment WHERE customer_id = ? AND idempotency_key = ?
                """, PaymentStore::read, customer, key);
        if (!stored.instruction().equals(instruction)) {
            throw new ResponseStatusException(CONFLICT, "Idempotency key was used for a different request");
        }
        return stored;
    }

    public List<Payment> listOwned(long customer) {
        return db.query("""
                SELECT * FROM payments.payment WHERE customer_id = ? ORDER BY created_at DESC LIMIT 50
                """, PaymentStore::read, customer);
    }

    public Payment findOwned(long customer, UUID id) {
        return db.query("SELECT * FROM payments.payment WHERE customer_id = ? AND id = ?",
                PaymentStore::read, customer, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
    }

    private static Payment read(ResultSet row, int index) throws SQLException {
        return new Payment(row.getObject("id", UUID.class),
                new Instruction(row.getLong("account_id"), row.getString("destination"), row.getLong("amount_minor"),
                        row.getString("remittance_information")),
                row.getString("status"), row.getString("clearing_reference"),
                row.getObject("created_at", OffsetDateTime.class), row.getObject("settlement_business_date", LocalDate.class));
    }
}
