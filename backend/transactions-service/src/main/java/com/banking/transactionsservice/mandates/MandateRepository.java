package com.banking.transactionsservice.mandates;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * JDBC access to the mandate tables. It uses {@link JdbcTemplate} rather than JPA because the tables use
 * PostgreSQL types (arrays, jsonb) that the H2 unit-test schema cannot create. Methods that mutate expect the
 * caller's transaction and, for anything touching counters, a prior {@link #lock}.
 */
@Repository
public class MandateRepository {
    private static final String COLUMNS = """
            id, user_id, from_account_id, payee_account_ids, currency, max_amount_per_payment, max_total_amount,
            max_uses, step_up_threshold, valid_until, purpose, status, used_amount, used_count, terms_signature,
            created_at, revoked_at
            """;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** An admitted payment attempt. {@code transactionId} is null while the transfer is in flight. */
    public record PaymentRow(long id, UUID mandateId, Long transactionId, BigDecimal amount, long toAccountId,
                             String agentRunId, String idempotencyKey, Instant createdAt, Instant claimedAt) {}

    private final JdbcTemplate jdbc;

    public MandateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(MandateRow mandate) {
        MandateTerms t = mandate.terms();
        jdbc.update(con -> {
            var ps = con.prepareStatement("""
                    INSERT INTO transactions_service.agent_mandates
                        (id, user_id, from_account_id, payee_account_ids, currency, max_amount_per_payment,
                         max_total_amount, max_uses, step_up_threshold, valid_until, purpose, status, used_amount,
                         used_count, terms_signature, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?, ?)
                    """);
            int i = 1;
            ps.setObject(i++, t.id());
            ps.setLong(i++, t.userId());
            ps.setLong(i++, t.fromAccountId());
            ps.setArray(i++, con.createArrayOf("bigint", t.payeeAccountIds().toArray(Long[]::new)));
            ps.setString(i++, t.currency());
            ps.setBigDecimal(i++, t.maxAmountPerPayment());
            ps.setBigDecimal(i++, t.maxTotalAmount());
            ps.setInt(i++, t.maxUses());
            ps.setBigDecimal(i++, t.stepUpThreshold());
            ps.setObject(i++, utc(t.validUntil()));
            ps.setString(i++, mandate.purpose());
            ps.setString(i++, mandate.status());
            ps.setString(i++, mandate.termsSignature());
            ps.setObject(i++, utc(mandate.createdAt()));
            ps.setObject(i, utc(mandate.createdAt()));
            return ps;
        });
    }

    /** The caller's mandate, locked FOR UPDATE until the transaction ends. Empty for an unknown or foreign id. */
    public Optional<MandateRow> lock(UUID id, long userId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM transactions_service.agent_mandates WHERE id = ? AND user_id = ? FOR UPDATE",
                MandateRepository::row, id, userId).stream().findFirst();
    }

    public Optional<MandateRow> find(UUID id, long userId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM transactions_service.agent_mandates WHERE id = ? AND user_id = ?",
                MandateRepository::row, id, userId).stream().findFirst();
    }

    public List<MandateRow> list(long userId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM transactions_service.agent_mandates WHERE user_id = ? ORDER BY created_at DESC, id DESC",
                MandateRepository::row, userId);
    }

    public void setStatus(UUID id, String status, Instant now) {
        jdbc.update("UPDATE transactions_service.agent_mandates SET status = ?, updated_at = ? WHERE id = ?",
                status, utc(now), id);
    }

    public void revoke(UUID id, Instant now) {
        jdbc.update("UPDATE transactions_service.agent_mandates SET status = 'REVOKED', revoked_at = ?, updated_at = ? WHERE id = ?",
                utc(now), utc(now), id);
    }

    /** Adds one use of {@code amount} and sets the status. The CHECK constraints refuse any overshoot. */
    public void addUsage(UUID id, BigDecimal amount, String status, Instant now) {
        jdbc.update("""
                UPDATE transactions_service.agent_mandates
                SET used_amount = used_amount + ?, used_count = used_count + 1, status = ?, updated_at = ?
                WHERE id = ?
                """, amount, status, utc(now), id);
    }

    /** Takes one use of {@code amount} back and sets the status. */
    public void removeUsage(UUID id, BigDecimal amount, String status, Instant now) {
        jdbc.update("""
                UPDATE transactions_service.agent_mandates
                SET used_amount = used_amount - ?, used_count = used_count - 1, status = ?, updated_at = ?
                WHERE id = ?
                """, amount, status, utc(now), id);
    }

    public Optional<PaymentRow> payment(UUID mandateId, String idempotencyKey) {
        return jdbc.query("SELECT * FROM transactions_service.agent_mandate_payments WHERE mandate_id = ? AND idempotency_key = ?",
                MandateRepository::payment, mandateId, idempotencyKey).stream().findFirst();
    }

    public void insertPayment(UUID mandateId, BigDecimal amount, long toAccountId, String agentRunId,
                              String idempotencyKey, Instant now) {
        jdbc.update("""
                INSERT INTO transactions_service.agent_mandate_payments
                    (mandate_id, transaction_id, amount, to_account_id, agent_run_id, idempotency_key, created_at, claimed_at)
                VALUES (?, NULL, ?, ?, ?, ?, ?, ?)
                """, mandateId, amount, toAccountId, agentRunId, idempotencyKey, utc(now), utc(now));
    }

    /** Re-admits a payment whose reservation was released while its transfer was in fact still completing. */
    public void insertCompletedPayment(UUID mandateId, long transactionId, BigDecimal amount, long toAccountId,
                                       String agentRunId, String idempotencyKey, Instant now) {
        jdbc.update("""
                INSERT INTO transactions_service.agent_mandate_payments
                    (mandate_id, transaction_id, amount, to_account_id, agent_run_id, idempotency_key, created_at, claimed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, mandateId, transactionId, amount, toAccountId, agentRunId, idempotencyKey, utc(now), utc(now));
    }

    public void claimPayment(long paymentId, Instant now) {
        jdbc.update("UPDATE transactions_service.agent_mandate_payments SET claimed_at = ? WHERE id = ?", utc(now), paymentId);
    }

    public void completePayment(long paymentId, long transactionId) {
        jdbc.update("UPDATE transactions_service.agent_mandate_payments SET transaction_id = ? WHERE id = ?",
                transactionId, paymentId);
    }

    public void deletePayment(long paymentId) {
        jdbc.update("DELETE FROM transactions_service.agent_mandate_payments WHERE id = ?", paymentId);
    }

    public List<PaymentRow> completedPayments(UUID mandateId) {
        return jdbc.query("""
                SELECT * FROM transactions_service.agent_mandate_payments
                WHERE mandate_id = ? AND transaction_id IS NOT NULL ORDER BY id DESC
                """, MandateRepository::payment, mandateId);
    }

    public boolean hasEvent(UUID mandateId, String eventType) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM transactions_service.agent_mandate_events WHERE mandate_id = ? AND event_type = ?)
                """, Boolean.class, mandateId, eventType));
    }

    public void event(UUID mandateId, long userId, String eventType, Map<String, ?> detail, String agentRunId, Instant now) {
        String json;
        try {
            json = JSON.writeValueAsString(detail);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        jdbc.update("""
                INSERT INTO transactions_service.agent_mandate_events
                    (mandate_id, user_id, event_type, detail, agent_run_id, occurred_at)
                VALUES (?, ?, ?, ?::jsonb, ?, ?)
                """, mandateId, userId, eventType, json, agentRunId, utc(now));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static MandateRow row(ResultSet rs, int rowNum) throws SQLException {
        Long[] payees = (Long[]) rs.getArray("payee_account_ids").getArray();
        var terms = new MandateTerms(rs.getObject("id", UUID.class), rs.getLong("user_id"), rs.getLong("from_account_id"),
                Arrays.asList(payees), rs.getString("currency"), rs.getBigDecimal("max_amount_per_payment"),
                rs.getBigDecimal("max_total_amount"), rs.getInt("max_uses"), rs.getBigDecimal("step_up_threshold"),
                rs.getObject("valid_until", OffsetDateTime.class).toInstant());
        OffsetDateTime revoked = rs.getObject("revoked_at", OffsetDateTime.class);
        return new MandateRow(terms, rs.getString("purpose"), rs.getString("status"), rs.getBigDecimal("used_amount"),
                rs.getInt("used_count"), rs.getString("terms_signature"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(), revoked == null ? null : revoked.toInstant());
    }

    private static PaymentRow payment(ResultSet rs, int rowNum) throws SQLException {
        return new PaymentRow(rs.getLong("id"), rs.getObject("mandate_id", UUID.class),
                rs.getObject("transaction_id", Long.class), rs.getBigDecimal("amount"), rs.getLong("to_account_id"),
                rs.getString("agent_run_id"), rs.getString("idempotency_key"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("claimed_at", OffsetDateTime.class).toInstant());
    }
}
