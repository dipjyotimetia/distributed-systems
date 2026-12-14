package com.banking.transactionsservice.service;

import com.banking.transactionsservice.contract.model.HeldAiIndicator;
import com.banking.transactionsservice.contract.model.HeldAiReview;
import com.banking.transactionsservice.contract.model.HeldAiReviewRequest;
import com.banking.transactionsservice.contract.model.HeldCustomerStats;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.entity.Transaction.TransactionType;
import com.banking.transactionsservice.repository.TransactionRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Support for the held-transfer review agent: the statistics it needs about the customer behind a HELD
 * transaction, and the advisory review it attaches. Reads only this service's own tables. The review never
 * changes the transaction.
 */
@Service
public class HeldReviewService {
    public static final int LOOKBACK_DAYS = 90;
    private static final int MAX_INDICATORS = 20;
    private static final Set<String> RISK_LEVELS = Set.of("LOW", "MEDIUM", "HIGH");
    private static final Set<String> RECOMMENDATIONS = Set.of("RELEASE", "REJECT", "ESCALATE");
    private static final TypeReference<List<HeldAiIndicator>> INDICATORS = new TypeReference<>() {};

    private static final String STATS_SQL = """
            SELECT
              COUNT(*) FILTER (WHERE status = 'COMPLETED') AS completed_count,
              COALESCE(ROUND(SUM(amount) FILTER (WHERE status = 'COMPLETED')::numeric, 2), 0) AS completed_total,
              ROUND((percentile_cont(0.5) WITHIN GROUP (ORDER BY amount) FILTER (WHERE status = 'COMPLETED'))::numeric, 2) AS median_amount,
              ROUND((MAX(amount) FILTER (WHERE status = 'COMPLETED'))::numeric, 2) AS max_amount,
              COUNT(*) FILTER (WHERE status = 'HELD') AS held_count,
              COUNT(*) FILTER (WHERE status = 'CANCELLED') AS cancelled_count,
              COUNT(*) FILTER (WHERE created_at >= ? AND status IN ('COMPLETED', 'PENDING', 'HELD')) AS last24h_count,
              COALESCE(ROUND(SUM(amount) FILTER (WHERE created_at >= ? AND status IN ('COMPLETED', 'PENDING', 'HELD'))::numeric, 2), 0) AS last24h_total
            FROM transactions_service.transactions
            WHERE user_id = ? AND id <> ? AND created_at >= ?
            """;

    private final JdbcTemplate jdbc;
    private final TransactionRepository transactions;
    private final ObjectMapper json = new ObjectMapper();

    public HeldReviewService(JdbcTemplate jdbc, TransactionRepository transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    /** One page of HELD transactions, newest first, each with its AI review summary (null when none). */
    public record HeldRow(com.banking.transactionsservice.dto.TransactionResponse transaction, String riskLevel,
                          String recommendation, OffsetDateTime reviewUpdatedAt) {}

    public record HeldPage(List<HeldRow> rows, Long nextBeforeId) {}

    public static final int DEFAULT_HELD_LIMIT = 50;
    public static final int MAX_HELD_LIMIT = 200;

    private static final String HELD_LIST_SQL = """
            SELECT t.id, t.user_id, t.from_account_id, t.to_account_id, t.amount, t.type, t.description, t.status,
                   t.created_at, t.processed_at, t.source_currency, t.fx_quote_id, t.fx_rate, t.fx_source_currency,
                   t.fx_target_currency, t.fx_converted_amount,
                   r.risk_level, r.recommendation, r.updated_at AS review_updated_at
            FROM transactions_service.transactions t
            LEFT JOIN transactions_service.held_ai_reviews r ON r.transaction_id = t.id
            WHERE t.status = 'HELD' AND (?::bigint IS NULL OR t.id < ?)
            ORDER BY t.id DESC
            LIMIT ?
            """;

    @Transactional(readOnly = true)
    public HeldPage listHeld(Integer limit, Long beforeId) {
        int size = limit == null ? DEFAULT_HELD_LIMIT : limit;
        if (size < 1 || size > MAX_HELD_LIMIT) {
            throw new CodedProblemException(HttpStatus.BAD_REQUEST, "INVALID_LIMIT",
                    "limit must be 1 to " + MAX_HELD_LIMIT);
        }
        List<HeldRow> rows = jdbc.query(HELD_LIST_SQL, (rs, n) -> {
            var response = new com.banking.transactionsservice.dto.TransactionResponse(rs.getLong("id"),
                    rs.getLong("user_id"), (Long) rs.getObject("from_account_id"), (Long) rs.getObject("to_account_id"),
                    rs.getBigDecimal("amount").doubleValue(), TransactionType.valueOf(rs.getString("type")),
                    rs.getString("description"), TransactionStatus.valueOf(rs.getString("status")),
                    rs.getObject("created_at", LocalDateTime.class), rs.getObject("processed_at", LocalDateTime.class));
            String currency = rs.getString("source_currency");
            if (currency != null && !currency.isBlank()) {
                response.setCurrency(currency);
            }
            if (rs.getString("fx_quote_id") != null && rs.getBigDecimal("fx_converted_amount") != null) {
                response.withFx(rs.getString("fx_quote_id"), rs.getBigDecimal("fx_rate").toPlainString(),
                        rs.getString("fx_source_currency"), rs.getString("fx_target_currency"),
                        com.banking.transactionsservice.fx.CurrencyMath.format(rs.getBigDecimal("fx_converted_amount"),
                                rs.getString("fx_target_currency")));
            }
            return new HeldRow(response, rs.getString("risk_level"), rs.getString("recommendation"),
                    rs.getObject("review_updated_at", OffsetDateTime.class));
        }, beforeId, beforeId, size + 1);
        if (rows.size() > size) {
            rows = new ArrayList<>(rows.subList(0, size));
            return new HeldPage(rows, rows.getLast().transaction().getId());
        }
        return new HeldPage(rows, null);
    }

    public Transaction requireTransaction(long id) {
        return transactions.findById(id).orElseThrow(() -> notFound("Transaction not found"));
    }

    /**
     * Statistics over the held transaction's customer in the {@value #LOOKBACK_DAYS} days before now, excluding
     * the held transaction itself. {@code last24h*} counts the customer's accepted movements (completed, pending
     * or held) in the last day. {@code payeePriorTransfers} is not limited by the lookback window.
     */
    @Transactional(readOnly = true)
    public HeldCustomerStats customerStats(Transaction held) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime last24h = now.minusHours(24);
        long user = held.getUserId();
        long id = held.getId();
        HeldCustomerStats stats = jdbc.queryForObject(STATS_SQL, (rs, row) -> {
            HeldCustomerStats value = new HeldCustomerStats(LOOKBACK_DAYS, rs.getInt("completed_count"),
                    money(rs.getBigDecimal("completed_total")), rs.getInt("held_count"), rs.getInt("cancelled_count"),
                    rs.getInt("last24h_count"), money(rs.getBigDecimal("last24h_total")), 0);
            value.setMedianAmount(rs.getBigDecimal("median_amount") == null ? null : money(rs.getBigDecimal("median_amount")));
            value.setMaxAmount(rs.getBigDecimal("max_amount") == null ? null : money(rs.getBigDecimal("max_amount")));
            return value;
        }, last24h, last24h, user, id, now.minusDays(LOOKBACK_DAYS));
        stats.setPayeePriorTransfers(held.getToAccountId() == null ? 0 : jdbc.queryForObject("""
                SELECT COUNT(*) FROM transactions_service.transactions
                WHERE user_id = ? AND id <> ? AND type = 'TRANSFER' AND status = 'COMPLETED' AND to_account_id = ?
                """, Integer.class, user, id, held.getToAccountId()));
        LocalDateTime first = jdbc.queryForObject(
                "SELECT MIN(created_at) FROM transactions_service.transactions WHERE user_id = ?",
                LocalDateTime.class, user);
        stats.setAccountAgeDays(first == null ? null : (int) Math.max(0, Duration.between(first, now).toDays()));
        return stats;
    }

    /** Upserts the review while holding a share lock on the transaction row, so a concurrent release waits. */
    @Transactional
    public HeldAiReview upsert(long transactionId, HeldAiReviewRequest request) {
        validate(request);
        List<String> status = jdbc.queryForList(
                "SELECT status FROM transactions_service.transactions WHERE id = ? FOR SHARE",
                String.class, transactionId);
        if (status.isEmpty()) {
            throw notFound("Transaction not found");
        }
        if (!TransactionStatus.HELD.name().equals(status.getFirst())) {
            throw new CodedProblemException(HttpStatus.CONFLICT, "NOT_HELD", "Transaction is not in HELD state");
        }
        String indicators;
        try {
            indicators = json.writeValueAsString(request.getIndicators());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw invalid("indicators could not be serialised");
        }
        return jdbc.queryForObject("""
                INSERT INTO transactions_service.held_ai_reviews
                    (transaction_id, risk_level, recommendation, summary, indicators, model, prompt_version, workflow_id)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?)
                ON CONFLICT (transaction_id) DO UPDATE SET
                    risk_level = EXCLUDED.risk_level, recommendation = EXCLUDED.recommendation,
                    summary = EXCLUDED.summary, indicators = EXCLUDED.indicators, model = EXCLUDED.model,
                    prompt_version = EXCLUDED.prompt_version, workflow_id = EXCLUDED.workflow_id, updated_at = now()
                RETURNING *
                """, this::map, transactionId, request.getRiskLevel().getValue(),
                request.getRecommendation().getValue(), request.getSummary(), indicators, request.getModel(),
                request.getPromptVersion(), request.getWorkflowId());
    }

    @Transactional(readOnly = true)
    public HeldAiReview get(long transactionId) {
        List<HeldAiReview> rows = jdbc.query(
                "SELECT * FROM transactions_service.held_ai_reviews WHERE transaction_id = ?", this::map, transactionId);
        if (rows.isEmpty()) {
            throw notFound("No AI review for this transaction");
        }
        return rows.getFirst();
    }

    private static void validate(HeldAiReviewRequest request) {
        if (request == null) {
            throw invalid("Request body is required");
        }
        if (request.getRiskLevel() == null || !RISK_LEVELS.contains(request.getRiskLevel().getValue())) {
            throw invalid("riskLevel must be LOW, MEDIUM or HIGH");
        }
        if (request.getRecommendation() == null || !RECOMMENDATIONS.contains(request.getRecommendation().getValue())) {
            throw invalid("recommendation must be RELEASE, REJECT or ESCALATE");
        }
        requireLength("summary", request.getSummary(), 2000);
        requireLength("workflowId", request.getWorkflowId(), 100);
        optionalLength("model", request.getModel(), 100);
        optionalLength("promptVersion", request.getPromptVersion(), 50);
        List<HeldAiIndicator> indicators = request.getIndicators();
        if (indicators == null) {
            throw invalid("indicators is required");
        }
        if (indicators.size() > MAX_INDICATORS) {
            throw invalid("indicators has at most " + MAX_INDICATORS + " entries");
        }
        for (HeldAiIndicator indicator : indicators) {
            if (indicator == null) {
                throw invalid("indicators must not contain null");
            }
            requireLength("indicator code", indicator.getCode(), 64);
            requireLength("indicator detail", indicator.getDetail(), 300);
        }
    }

    private static void requireLength(String name, String value, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw invalid(name + " must be 1 to " + max + " characters");
        }
    }

    private static void optionalLength(String name, String value, int max) {
        if (value != null && value.length() > max) {
            throw invalid(name + " must be at most " + max + " characters");
        }
    }

    private HeldAiReview map(ResultSet rs, int row) throws SQLException {
        List<HeldAiIndicator> indicators;
        try {
            indicators = new ArrayList<>(json.readValue(rs.getString("indicators"), INDICATORS));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("Stored indicators are not valid JSON", e);
        }
        HeldAiReview review = new HeldAiReview(rs.getLong("transaction_id"),
                HeldAiReview.RiskLevelEnum.fromValue(rs.getString("risk_level")),
                HeldAiReview.RecommendationEnum.fromValue(rs.getString("recommendation")),
                rs.getString("summary"), indicators, rs.getString("workflow_id"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class));
        review.setModel(rs.getString("model"));
        review.setPromptVersion(rs.getString("prompt_version"));
        return review;
    }

    private static String money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static CodedProblemException notFound(String detail) {
        return new CodedProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", detail);
    }

    private static CodedProblemException invalid(String detail) {
        return new CodedProblemException(HttpStatus.BAD_REQUEST, "INVALID_REVIEW", detail);
    }
}
