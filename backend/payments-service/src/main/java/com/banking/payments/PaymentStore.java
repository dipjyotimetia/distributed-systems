package com.banking.payments;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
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

    /** {@code merchantCategory} is null when the payer gave none; the column stores that as ''. */
    public record Instruction(long accountId, String destination, long amountMinor, String merchantCategory,
                              String creditorName, String remittanceInformation) {
        public Instruction(long accountId, String destination, long amountMinor) {
            this(accountId, destination, amountMinor, null, "", "");
        }

        public Instruction {
            if (merchantCategory != null && merchantCategory.isEmpty()) merchantCategory = null;
            creditorName = normalizeCreditorName(creditorName);
            remittanceInformation = normalizeRemittance(remittanceInformation);
        }

        /** A blank or NOTPROVIDED name means the payment has no creditor to screen. */
        public static String normalizeCreditorName(String raw) {
            if (raw == null) return "";
            String name = raw.trim();
            if (name.isEmpty() || name.equalsIgnoreCase("NOTPROVIDED")) return "";
            if (name.length() > 140) throw new IllegalArgumentException("Creditor name is too long");
            for (int i = 0; i < name.length(); ) {
                int point = name.codePointAt(i);
                if (point < 0x20 || point == 0x7f) throw new IllegalArgumentException("Creditor name has a control character");
                i += Character.charCount(point);
            }
            return name;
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
                          OffsetDateTime createdAt, LocalDate settlementBusinessDate, LocalDate requestedExecutionDate) {}

    private final JdbcTemplate db;
    private final PaymentLifecycle lifecycle;

    public PaymentStore(JdbcTemplate db, PaymentLifecycle lifecycle) {
        this.db = db;
        this.lifecycle = lifecycle;
    }

    public record Keyed(String key, Instruction instruction, LocalDate requestedExecution) {}

    /** Initiates every payment in one transaction: all are accepted or none is. */
    @Transactional
    public List<Payment> initiateAll(long customer, List<Keyed> payments, LocalDate today) {
        return payments.stream().map(payment -> initiate(customer, payment.key(), payment.instruction(), payment.requestedExecution(), today)).toList();
    }

    @Transactional
    public Payment initiate(long customer, String key, Instruction instruction) {
        return initiate(customer, key, instruction, null, null);
    }

    /**
     * A requested execution date after {@code today} is warehoused: the row is SCHEDULED and no workflow
     * outbox row is written, so the payment cannot be executed early. A null date, or a date of today or
     * earlier, starts the workflow immediately.
     */
    @Transactional
    public Payment initiate(long customer, String key, Instruction instruction, LocalDate requestedExecution, LocalDate today) {
        boolean warehouse = requestedExecution != null && today != null && requestedExecution.isAfter(today);
        String status = warehouse ? "SCHEDULED" : "PENDING";
        UUID id = UUID.randomUUID();
        int inserted = db.update("""
                INSERT INTO payments.payment
                    (id, customer_id, idempotency_key, account_id, destination, amount_minor, merchant_category, creditor_name,
                     remittance_information, status, trace_parent, requested_execution_date)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                """, id, customer, key, instruction.accountId(), instruction.destination(), instruction.amountMinor(),
                instruction.merchantCategory() == null ? "" : instruction.merchantCategory(), instruction.creditorName(),
                instruction.remittanceInformation(), status, PaymentTracing.currentParent(), requestedExecution);
        if (inserted == 1) {
            lifecycle.append(id, status, warehouse ? "WAREHOUSED" : "REQUEST_RECEIVED");
            if (!warehouse) {
                db.update("""
                        INSERT INTO payments.outbox (id, payment_id, destination, body)
                        VALUES (?, ?, 'WORKFLOW', ''::bytea)
                        """, UUID.randomUUID(), id);
            }
        }
        Payment stored = db.queryForObject("""
                SELECT * FROM payments.payment WHERE customer_id = ? AND idempotency_key = ?
                """, PaymentStore::read, customer, key);
        // Rows accepted before V10 have no stored execution date; resending their pain.001 must stay idempotent.
        boolean differentDate = stored.requestedExecutionDate() != null
                && !Objects.equals(stored.requestedExecutionDate(), requestedExecution);
        if (!stored.instruction().equals(instruction) || differentDate) {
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
                        row.getString("merchant_category"), row.getString("creditor_name"), row.getString("remittance_information")),
                row.getString("status"), row.getString("clearing_reference"),
                row.getObject("created_at", OffsetDateTime.class), row.getObject("settlement_business_date", LocalDate.class),
                row.getObject("requested_execution_date", LocalDate.class));
    }
}
