package com.banking.transactionsservice.controller;

import com.banking.transactionsservice.advice.GlobalExceptionHandler;
import com.banking.transactionsservice.contract.ContractJson;
import com.banking.transactionsservice.contract.model.HeldAiIndicator;
import com.banking.transactionsservice.contract.model.HeldAiReview;
import com.banking.transactionsservice.contract.model.HeldCustomerStats;
import com.banking.transactionsservice.dto.TransactionResponse;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.security.AiReviewerInternalTokens;
import com.banking.transactionsservice.security.JwtAuthenticationEntryPoint;
import com.banking.transactionsservice.security.JwtRequestFilter;
import com.banking.transactionsservice.security.JwtTokenUtil;
import com.banking.transactionsservice.security.SecurityConfig;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.HeldReviewService;
import com.banking.transactionsservice.service.TransactionService;
import com.banking.transactionsservice.service.TransferHoldService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The role matrix of the held-transfer review endpoints, through the real security filter chain. */
@WebMvcTest(TransactionAdminController.class)
@ContextConfiguration(classes = {TransactionAdminController.class, GlobalExceptionHandler.class, SecurityConfig.class,
        JwtRequestFilter.class, JwtTokenUtil.class, JwtAuthenticationEntryPoint.class, AiReviewerInternalTokens.class,
        ContractJson.class, TransactionAdminReviewSecurityTest.NoDoubleFilter.class})
@TestPropertySource(properties = {
        "jwt.secret=" + TransactionAdminReviewSecurityTest.CUSTOMER_KEY,
        "jwt.expiration=86400000",
        "AI_REVIEWER_INTERNAL_SECRET=" + TransactionAdminReviewSecurityTest.INTERNAL_KEY})
class TransactionAdminReviewSecurityTest {
    static final String CUSTOMER_KEY = "synthetic-transactions-service-test-signing-key";
    static final String INTERNAL_KEY = "synthetic-ai-reviewer-internal-test-signing-key";
    private static final String HELD = "/api/v1/transactions/admin/held";
    private static final String CONTEXT = "/api/v1/transactions/admin/7/review-context";
    private static final String REVIEW = "/api/v1/transactions/admin/7/ai-review";
    private static final String BODY = """
            {"riskLevel":"HIGH","recommendation":"REJECT","summary":"Large first-time payee",
             "indicators":[{"code":"NEW_PAYEE","detail":"No prior transfers"}],
             "model":"m","promptVersion":"v1","workflowId":"held-review-7"}
            """;

    /** The request filter is a bean, so MockMvc would also run it ahead of the security chain; run it once, inside. */
    @org.springframework.context.annotation.Configuration
    // Class-based proxies, as in the running service (Boot default), so the controller keeps its mappings.
    @org.springframework.context.annotation.EnableAspectJAutoProxy(proxyTargetClass = true)
    static class NoDoubleFilter {
        @org.springframework.context.annotation.Bean
        org.springframework.boot.web.servlet.FilterRegistrationBean<JwtRequestFilter> jwtRequestFilterRegistration(JwtRequestFilter filter) {
            var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(filter);
            registration.setEnabled(false);
            return registration;
        }
    }

    @Autowired private MockMvc mvc;
    @MockitoBean private TransferHoldService holds;
    @MockitoBean private TransactionService transactions;
    @MockitoBean private HeldReviewService reviews;

    @BeforeEach
    void stub() {
        var held = new Transaction(5L, 10L, 20L, new BigDecimal("5000.00"), Transaction.TransactionType.TRANSFER, "x");
        when(reviews.requireTransaction(7L)).thenReturn(held);
        when(reviews.customerStats(held)).thenReturn(new HeldCustomerStats(90, 3, "300.00", 0, 0, 1, "10.00", 0));
        when(transactions.convertToResponse(held)).thenReturn(new TransactionResponse(7L, 5L, 10L, 20L, 5000.0,
                Transaction.TransactionType.TRANSFER, "x", Transaction.TransactionStatus.HELD, LocalDateTime.now(), null));
        var review = new HeldAiReview(7L, HeldAiReview.RiskLevelEnum.HIGH, HeldAiReview.RecommendationEnum.REJECT,
                "s", List.of(new HeldAiIndicator("NEW_PAYEE", "d")), "held-review-7", OffsetDateTime.now(), OffsetDateTime.now());
        when(reviews.upsert(eq(7L), any())).thenReturn(review);
        when(reviews.get(7L)).thenReturn(review);
        when(reviews.get(8L)).thenThrow(new CodedProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "none"));
    }

    private static String customer(String roles) {
        return Jwts.builder().subject("someone").claim("userId", 1L).claim("roles", roles)
                .expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(CUSTOMER_KEY.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private static String reviewer() {
        Instant now = Instant.now();
        return Jwts.builder().subject("ai-worker").issuer("ai-worker").audience().add("ai-review-internal").and()
                .claim("roles", List.of("AI_REVIEWER")).issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(INTERNAL_KEY.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    @Test
    void reviewContextIsOpenToAdminAndTheReviewerOnly() throws Exception {
        mvc.perform(get(CONTEXT).header("Authorization", bearer(customer("ADMIN")))).andExpect(status().isOk())
                .andExpect(jsonPath("$.customerStats.lookbackDays").value(90))
                .andExpect(jsonPath("$.customerStats.completedTotal").value("300.00"))
                .andExpect(jsonPath("$.transaction.id").value(7));
        mvc.perform(get(CONTEXT).header("Authorization", bearer(reviewer()))).andExpect(status().isOk());
        mvc.perform(get(CONTEXT).header("Authorization", bearer(customer("USER")))).andExpect(status().isForbidden());
        mvc.perform(get(CONTEXT)).andExpect(status().isUnauthorized());
    }

    @Test
    void attachingAReviewIsForTheReviewerOnlyNotEvenAnAdmin() throws Exception {
        mvc.perform(put(REVIEW).header("Authorization", bearer(reviewer())).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk()).andExpect(jsonPath("$.transactionId").value(7))
                .andExpect(jsonPath("$.riskLevel").value("HIGH"));
        mvc.perform(put(REVIEW).header("Authorization", bearer(customer("ADMIN"))).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isForbidden());
        mvc.perform(put(REVIEW).header("Authorization", bearer(customer("USER"))).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isForbidden());
        mvc.perform(put(REVIEW).contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isUnauthorized());
        verify(reviews, times(1)).upsert(eq(7L), any());
    }

    @Test
    void readingTheReviewIsForAdminOnly() throws Exception {
        mvc.perform(get(REVIEW).header("Authorization", bearer(customer("ADMIN")))).andExpect(status().isOk())
                .andExpect(jsonPath("$.workflowId").value("held-review-7"));
        mvc.perform(get("/api/v1/transactions/admin/8/ai-review").header("Authorization", bearer(customer("ADMIN"))))
                .andExpect(status().isNotFound());
        mvc.perform(get(REVIEW).header("Authorization", bearer(customer("USER")))).andExpect(status().isForbidden());
        // The reviewer token is not accepted for the read, nor for any other endpoint.
        mvc.perform(get(REVIEW).header("Authorization", bearer(reviewer()))).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/transactions/admin/7/release").header("Authorization", bearer(reviewer())))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/transactions/admin/7/reject").header("Authorization", bearer(reviewer())))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(holds);
    }

    @Test
    void listingHeldTransfersIsForAdminOnlyAndDoesNotCollideWithTheIdRoutes() throws Exception {
        var row = new HeldReviewService.HeldRow(new TransactionResponse(7L, 5L, 10L, 20L, 5000.0,
                Transaction.TransactionType.TRANSFER, "x", Transaction.TransactionStatus.HELD, LocalDateTime.now(), null),
                "HIGH", "REJECT", OffsetDateTime.now());
        var unreviewed = new HeldReviewService.HeldRow(new TransactionResponse(6L, 5L, 10L, 20L, 6000.0,
                Transaction.TransactionType.TRANSFER, "y", Transaction.TransactionStatus.HELD, LocalDateTime.now(), null),
                null, null, null);
        when(reviews.listHeld(any(), any())).thenReturn(new HeldReviewService.HeldPage(List.of(row, unreviewed), 6L));
        mvc.perform(get(HELD).header("Authorization", bearer(customer("ADMIN")))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].transaction.id").value(7))
                .andExpect(jsonPath("$.items[0].aiReview.riskLevel").value("HIGH"))
                .andExpect(jsonPath("$.items[0].aiReview.recommendation").value("REJECT"))
                .andExpect(jsonPath("$.items[1].aiReview").doesNotExist())
                .andExpect(jsonPath("$.nextBeforeId").value(6));
        mvc.perform(get(HELD).param("limit", "10").param("beforeId", "9")
                .header("Authorization", bearer(customer("ADMIN")))).andExpect(status().isOk());
        verify(reviews).listHeld(10, 9L);
        mvc.perform(get(HELD).header("Authorization", bearer(customer("USER")))).andExpect(status().isForbidden());
        mvc.perform(get(HELD)).andExpect(status().isUnauthorized());
        // The reviewer token's allowlist is exactly the two review paths: the listing is not one of them.
        mvc.perform(get(HELD).header("Authorization", bearer(reviewer()))).andExpect(status().isUnauthorized());
        // The numeric id routes still resolve beside it.
        mvc.perform(get(CONTEXT).header("Authorization", bearer(customer("ADMIN")))).andExpect(status().isOk());
        verify(reviews, times(2)).listHeld(any(), any());
    }

    @Test
    void releaseAndRejectStayAdminOnly() throws Exception {
        mvc.perform(post("/api/v1/transactions/admin/7/release").header("Authorization", bearer(customer("USER"))))
                .andExpect(status().isForbidden());
        verify(holds, never()).release(anyLong(), anyLong());
    }
}
