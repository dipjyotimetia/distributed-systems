package com.banking.transactionsservice.integration;

import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.contract.model.HeldAiIndicator;
import com.banking.transactionsservice.contract.model.HeldAiReview;
import com.banking.transactionsservice.contract.model.HeldAiReviewRequest;
import com.banking.transactionsservice.contract.model.HeldCustomerStats;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.HeldReviewService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Review-context statistics and the review upsert, against real Postgres (Flyway migrations applied). */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "MICROSVC_TX_POSTGRES_URL", matches = ".+")
class HeldReviewPostgresTest {
    @Autowired private HeldReviewService reviews;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AccountsServiceClient accounts;
    @MockitoBean private FraudServiceClient fraud;

    private static long newUser() {
        return 2_000_000L + Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);
    }

    private long insert(long user, long from, Long to, String amount, String type, String status, LocalDateTime createdAt) {
        return jdbc.queryForObject("""
                INSERT INTO transactions_service.transactions
                    (user_id, from_account_id, to_account_id, amount, type, status, created_at)
                VALUES (?, ?, ?, ?::double precision, ?, ?, ?) RETURNING id
                """, Long.class, user, from, to, amount, type, status, Timestamp.valueOf(createdAt));
    }

    private Transaction held(long id) {
        return reviews.requireTransaction(id);
    }

    private static HeldAiReviewRequest request(String summary) {
        return new HeldAiReviewRequest(HeldAiReviewRequest.RiskLevelEnum.MEDIUM, HeldAiReviewRequest.RecommendationEnum.ESCALATE,
                summary, List.of(new HeldAiIndicator("NEW_PAYEE", "No prior transfers to this account")), "held-review-1")
                .model("fixture").promptVersion("v1");
    }

    @Test
    void statsCoverTheCustomersOwnRecentHistoryOnly() {
        long user = newUser();
        long other = newUser();
        LocalDateTime now = LocalDateTime.now();
        // Completed transfers to payee 900: 100, 200, 600 within 90 days; one older than the lookback.
        insert(user, 1, 900L, "100.00", "TRANSFER", "COMPLETED", now.minusDays(60));
        insert(user, 1, 900L, "200.00", "TRANSFER", "COMPLETED", now.minusDays(30));
        insert(user, 1, 900L, "600.00", "TRANSFER", "COMPLETED", now.minusHours(2));
        insert(user, 1, 900L, "9999.00", "TRANSFER", "COMPLETED", now.minusDays(120));
        // A completed transfer to another payee, a deposit, and non-completed rows.
        insert(user, 1, 901L, "50.00", "TRANSFER", "COMPLETED", now.minusDays(10));
        insert(user, 1, 902L, "70.00", "TRANSFER", "FAILED", now.minusDays(5));
        insert(user, 1, 902L, "80.00", "TRANSFER", "CANCELLED", now.minusDays(4));
        insert(user, 1, 902L, "90.00", "TRANSFER", "CANCELLED", now.minusDays(3));
        insert(user, 1, 902L, "1000.00", "TRANSFER", "HELD", now.minusDays(2));
        // Someone else's activity must not leak in.
        insert(other, 2, 900L, "5000.00", "TRANSFER", "COMPLETED", now.minusHours(1));
        long subject = insert(user, 1, 900L, "7000.00", "TRANSFER", "HELD", now.minusMinutes(1));

        HeldCustomerStats stats = reviews.customerStats(held(subject));

        assertEquals(90, stats.getLookbackDays());
        // Completed in window: 100, 200, 600, 50.
        assertEquals(4, stats.getCompletedCount());
        assertEquals("950.00", stats.getCompletedTotal());
        assertEquals("150.00", stats.getMedianAmount()); // median of 50, 100, 200, 600
        assertEquals("600.00", stats.getMaxAmount());
        assertEquals(1, stats.getHeldCount()); // excludes the subject
        assertEquals(2, stats.getCancelledCount());
        // Last 24h: the 600 completed 2 hours ago (+ nothing else; the subject is excluded).
        assertEquals(1, stats.getLast24hCount());
        assertEquals("600.00", stats.getLast24hTotal());
        // Completed transfers to payee 900 ever, including the old one.
        assertEquals(4, stats.getPayeePriorTransfers());
        assertEquals(120, stats.getAccountAgeDays());
    }

    @Test
    void aCustomerWithNoHistoryHasEmptyStats() {
        long user = newUser();
        long subject = insert(user, 1, 903L, "5000.00", "TRANSFER", "HELD", LocalDateTime.now());
        HeldCustomerStats stats = reviews.customerStats(held(subject));
        assertEquals(0, stats.getCompletedCount());
        assertEquals("0.00", stats.getCompletedTotal());
        assertNull(stats.getMedianAmount());
        assertNull(stats.getMaxAmount());
        assertEquals(0, stats.getHeldCount());
        assertEquals(0, stats.getCancelledCount());
        assertEquals(0, stats.getLast24hCount());
        assertEquals("0.00", stats.getLast24hTotal());
        assertEquals(0, stats.getPayeePriorTransfers());
        assertEquals(0, stats.getAccountAgeDays());
    }

    @Test
    void upsertStoresThenReplacesTheReviewAndRefusesAnyTransactionThatIsNotHeld() {
        long user = newUser();
        long subject = insert(user, 1, 904L, "5000.00", "TRANSFER", "HELD", LocalDateTime.now());

        HeldAiReview first = reviews.upsert(subject, request("first"));
        assertEquals(subject, first.getTransactionId());
        assertEquals("first", first.getSummary());
        assertEquals(1, first.getIndicators().size());
        assertEquals("NEW_PAYEE", first.getIndicators().getFirst().getCode());
        assertEquals("fixture", first.getModel());

        HeldAiReview second = reviews.upsert(subject, request("second"));
        assertEquals("second", second.getSummary());
        assertEquals(first.getCreatedAt().toInstant(), second.getCreatedAt().toInstant());
        assertFalse(second.getUpdatedAt().isBefore(first.getUpdatedAt()));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM transactions_service.held_ai_reviews WHERE transaction_id = ?", Integer.class, subject));
        assertEquals("second", reviews.get(subject).getSummary());

        // Once the transaction leaves HELD, the review can no longer be written, but stays readable.
        jdbc.update("UPDATE transactions_service.transactions SET status = 'CANCELLED' WHERE id = ?", subject);
        var notHeld = assertThrows(CodedProblemException.class, () -> reviews.upsert(subject, request("late")));
        assertEquals(409, notHeld.getStatusCode().value());
        assertEquals("NOT_HELD", notHeld.code());
        assertEquals("second", reviews.get(subject).getSummary());
    }

    @Test
    void missingTransactionsAndReviewsAreNotFound() {
        assertEquals(404, assertThrows(CodedProblemException.class, () -> reviews.upsert(Long.MAX_VALUE, request("x"))).getStatusCode().value());
        assertEquals(404, assertThrows(CodedProblemException.class, () -> reviews.requireTransaction(Long.MAX_VALUE)).getStatusCode().value());
        long subject = insert(newUser(), 1, 905L, "5000.00", "TRANSFER", "HELD", LocalDateTime.now());
        assertEquals(404, assertThrows(CodedProblemException.class, () -> reviews.get(subject)).getStatusCode().value());
    }

    @Test
    void invalidReviewsAreRejectedBeforeAnythingIsWritten() {
        long subject = insert(newUser(), 1, 906L, "5000.00", "TRANSFER", "HELD", LocalDateTime.now());
        assertEquals(400, assertThrows(CodedProblemException.class, () -> reviews.upsert(subject, request(""))).getStatusCode().value());
        assertEquals(400, assertThrows(CodedProblemException.class, () -> reviews.upsert(subject, request("x".repeat(2001)))).getStatusCode().value());
        var tooMany = request("ok").indicators(java.util.stream.IntStream.range(0, 21)
                .mapToObj(i -> new HeldAiIndicator("C" + i, "d")).toList());
        assertEquals(400, assertThrows(CodedProblemException.class, () -> reviews.upsert(subject, tooMany)).getStatusCode().value());
        var longCode = request("ok").indicators(List.of(new HeldAiIndicator("c".repeat(65), "d")));
        assertEquals(400, assertThrows(CodedProblemException.class, () -> reviews.upsert(subject, longCode)).getStatusCode().value());
        var longDetail = request("ok").indicators(List.of(new HeldAiIndicator("c", "d".repeat(301))));
        assertEquals(400, assertThrows(CodedProblemException.class, () -> reviews.upsert(subject, longDetail)).getStatusCode().value());
        var noWorkflow = request("ok").workflowId(" ");
        assertEquals(400, assertThrows(CodedProblemException.class, () -> reviews.upsert(subject, noWorkflow)).getStatusCode().value());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM transactions_service.held_ai_reviews WHERE transaction_id = ?", Integer.class, subject));
        // 20 indicators is allowed.
        var max = request("ok").indicators(java.util.stream.IntStream.range(0, 20)
                .mapToObj(i -> new HeldAiIndicator("C" + i, "d")).toList());
        assertEquals(20, reviews.upsert(subject, max).getIndicators().size());
    }

    @Test
    void heldListReturnsOnlyHeldRowsNewestFirstWithTheReviewJoinedAndPages() {
        long user = newUser();
        LocalDateTime now = LocalDateTime.now();
        long done = insert(user, 1, 910L, "10.00", "TRANSFER", "COMPLETED", now);
        long a = insert(user, 1, 910L, "5000.00", "TRANSFER", "HELD", now);
        long b = insert(user, 1, 911L, "6000.00", "TRANSFER", "HELD", now);
        long c = insert(user, 1, 912L, "7000.00", "TRANSFER", "HELD", now);
        long cancelled = insert(user, 1, 913L, "8000.00", "TRANSFER", "CANCELLED", now);
        jdbc.update("UPDATE transactions_service.transactions SET source_currency = 'AUD' WHERE id = ?", b);
        reviews.upsert(b, request("b review"));

        var all = reviews.listHeld(200, null).rows().stream().map(r -> r.transaction().getId()).toList();
        assertTrue(all.containsAll(List.of(a, b, c)));
        assertFalse(all.contains(done));
        assertFalse(all.contains(cancelled));
        assertEquals(all.stream().sorted(java.util.Comparator.reverseOrder()).toList(), all);

        var page = reviews.listHeld(200, c + 1).rows();
        assertEquals(c, page.getFirst().transaction().getId());
        assertNull(page.getFirst().riskLevel());
        assertNull(page.getFirst().reviewUpdatedAt());
        assertNull(page.getFirst().transaction().getCurrency());
        var reviewed = page.stream().filter(r -> r.transaction().getId() == b).findFirst().orElseThrow();
        assertEquals("MEDIUM", reviewed.riskLevel());
        assertEquals("ESCALATE", reviewed.recommendation());
        assertNotNull(reviewed.reviewUpdatedAt());
        assertEquals(6000.0, reviewed.transaction().getAmount());
        assertEquals("AUD", reviewed.transaction().getCurrency());

        // limit and beforeId: a one-row page points at the next one.
        var first = reviews.listHeld(1, c + 1);
        assertEquals(1, first.rows().size());
        assertEquals(c, first.rows().getFirst().transaction().getId());
        assertEquals(c, first.nextBeforeId());
        var second = reviews.listHeld(1, first.nextBeforeId());
        assertEquals(b, second.rows().getFirst().transaction().getId());
        // Fewer rows than the limit: no further page.
        var tail = reviews.listHeld(200, a + 1);
        assertNull(tail.nextBeforeId());
        assertEquals(a, tail.rows().stream().map(r -> r.transaction().getId()).filter(i -> i == a).findFirst().orElseThrow());
        assertEquals(400, assertThrows(CodedProblemException.class, () -> reviews.listHeld(0, null)).getStatusCode().value());
        assertEquals(400, assertThrows(CodedProblemException.class, () -> reviews.listHeld(201, null)).getStatusCode().value());
    }
}
