package com.banking.transactionsservice.security;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

class AiReviewerInternalTokensTest {
    private static final String CONTEXT = "/api/v1/transactions/admin/42/review-context";
    private static final String REVIEW = "/api/v1/transactions/admin/42/ai-review";
    private static final String CUSTOMER_KEY = "synthetic-transactions-service-test-signing-key";
    private static final String INTERNAL_KEY = "synthetic-ai-reviewer-internal-test-signing-key";
    private final JwtTokenUtil tokens = new JwtTokenUtil();
    private final AiReviewerInternalTokens internal = new AiReviewerInternalTokens();
    private final JwtRequestFilter filter = new JwtRequestFilter();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(tokens, "jwtSecret", CUSTOMER_KEY);
        ReflectionTestUtils.setField(internal, "customerSecret", CUSTOMER_KEY);
        ReflectionTestUtils.setField(internal, "internalSecret", INTERNAL_KEY);
        ReflectionTestUtils.setField(filter, "jwtTokenUtil", tokens);
        ReflectionTestUtils.setField(filter, "aiReviewerTokens", internal);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private boolean authenticated(String method, String path, String token) throws Exception {
        SecurityContextHolder.clearContext();
        var request = new MockHttpServletRequest(method, path);
        request.addHeader("Authorization", "Bearer " + token);
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        return SecurityContextHolder.getContext().getAuthentication() != null;
    }

    private static String token(Instant expiration, Instant issuedAt, String issuer, String audience, Object roles, String key) {
        var builder = Jwts.builder().subject("ai-worker").expiration(Date.from(expiration));
        if (issuer != null) {
            builder.issuer(issuer);
        }
        if (audience != null) {
            builder.audience().add(audience);
        }
        if (issuedAt != null) {
            builder.issuedAt(Date.from(issuedAt));
        }
        if (roles != null) {
            builder.claim("roles", roles);
        }
        return builder.signWith(Keys.hmacShaKeyFor(key.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private static String valid() {
        Instant now = Instant.now();
        return token(now.plusSeconds(60), now, "ai-worker", "ai-review-internal", List.of("AI_REVIEWER"), INTERNAL_KEY);
    }

    @Test
    void acceptsTheTwoAllowlistedRequestsWithTheReviewerRole() throws Exception {
        assertTrue(authenticated("GET", CONTEXT, valid()));
        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertEquals(1, auth.getAuthorities().size());
        assertEquals("ROLE_AI_REVIEWER", auth.getAuthorities().iterator().next().getAuthority());
        assertTrue(authenticated("PUT", REVIEW, valid()));
    }

    @Test
    void rejectsEveryOtherMethodAndPath() throws Exception {
        String token = valid();
        assertFalse(authenticated("PUT", CONTEXT, token));
        assertFalse(authenticated("POST", CONTEXT, token));
        assertFalse(authenticated("GET", REVIEW, token));
        assertFalse(authenticated("DELETE", REVIEW, token));
        assertFalse(authenticated("POST", "/api/v1/transactions/admin/42/release", token));
        assertFalse(authenticated("POST", "/api/v1/transactions/admin/42/reject", token));
        assertFalse(authenticated("GET", "/api/v1/transactions", token));
        assertFalse(authenticated("GET", "/api/v1/transactions/42", token));
        assertFalse(authenticated("POST", "/api/v1/movements", token));
        assertFalse(authenticated("PUT", "/api/v1/transactions/admin/abc/ai-review", token));
        assertFalse(authenticated("PUT", "/api/v1/transactions/admin/42/ai-review/", token));
        assertFalse(authenticated("PUT", "/api/v1/transactions/admin/42/../ai-review", token));
        assertFalse(authenticated("PUT", "/api/v1/transactions/admin/42/ai-review/extra", token));
    }

    @Test
    void rejectsWrongIssuerAudienceAndRole() throws Exception {
        Instant now = Instant.now();
        Instant exp = now.plusSeconds(60);
        List<String> role = List.of("AI_REVIEWER");
        assertFalse(authenticated("GET", CONTEXT, token(exp, now, "someone-else", "ai-review-internal", role, INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(exp, now, null, "ai-review-internal", role, INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(exp, now, "ai-worker", "openbanking-internal", role, INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(exp, now, "ai-worker", null, role, INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(exp, now, "ai-worker", "ai-review-internal", List.of("ADMIN"), INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(exp, now, "ai-worker", "ai-review-internal", List.of("AI_REVIEWER", "ADMIN"), INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(exp, now, "ai-worker", "ai-review-internal", "AI_REVIEWER", INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(exp, now, "ai-worker", "ai-review-internal", null, INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(exp, now, "ai-worker", "ai-review-internal", role, INTERNAL_KEY + "-other")));
        assertFalse(authenticated("GET", CONTEXT, "garbage"));
    }

    @Test
    void enforcesTheShortLifetimeAndClockSkew() throws Exception {
        Instant now = Instant.now();
        List<String> role = List.of("AI_REVIEWER");
        // Lifetime over two minutes, measured from iat and from now.
        assertFalse(authenticated("GET", CONTEXT, token(now.plusSeconds(300), now, "ai-worker", "ai-review-internal", role, INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(now.plusSeconds(300), now.plusSeconds(200), "ai-worker", "ai-review-internal", role, INTERNAL_KEY)));
        assertFalse(authenticated("GET", CONTEXT, token(now.plusSeconds(121), now, "ai-worker", "ai-review-internal", role, INTERNAL_KEY)));
        // Missing iat.
        assertFalse(authenticated("GET", CONTEXT, token(now.plusSeconds(60), null, "ai-worker", "ai-review-internal", role, INTERNAL_KEY)));
        // Expired beyond the skew; expired within the skew is tolerated.
        assertFalse(authenticated("GET", CONTEXT, token(now.minusSeconds(120), now.minusSeconds(180), "ai-worker", "ai-review-internal", role, INTERNAL_KEY)));
        assertTrue(authenticated("GET", CONTEXT, token(now.minusSeconds(10), now.minusSeconds(70), "ai-worker", "ai-review-internal", role, INTERNAL_KEY)));
        // Issued in the future beyond the skew allowance.
        assertFalse(authenticated("GET", CONTEXT, token(now.plusSeconds(200), now.plusSeconds(150), "ai-worker", "ai-review-internal", role, INTERNAL_KEY)));
        // Exactly two minutes is fine.
        assertTrue(authenticated("GET", CONTEXT, token(now.plusSeconds(120), now, "ai-worker", "ai-review-internal", role, INTERNAL_KEY)));
    }

    @Test
    void rejectsEverythingWhenTheSecretIsUnsetOrUnsafe() throws Exception {
        String token = valid();
        ReflectionTestUtils.setField(internal, "internalSecret", "");
        assertFalse(authenticated("GET", CONTEXT, token));
        ReflectionTestUtils.setField(internal, "internalSecret", null);
        assertFalse(authenticated("GET", CONTEXT, token));
        // Equal to the customer key: the second key is not accepted.
        ReflectionTestUtils.setField(internal, "internalSecret", CUSTOMER_KEY);
        Instant now = Instant.now();
        assertTrue(internal.verify("GET", CONTEXT, token(now.plusSeconds(60), now, "ai-worker", "ai-review-internal",
                List.of("AI_REVIEWER"), CUSTOMER_KEY)).isEmpty());
        // Too short for HS256.
        ReflectionTestUtils.setField(internal, "internalSecret", "short");
        assertTrue(internal.verify("GET", CONTEXT, token).isEmpty());
    }

    @Test
    void startupValidationWarnsButNeverFails() {
        for (String secret : new String[] {null, "", "short", CUSTOMER_KEY, INTERNAL_KEY}) {
            ReflectionTestUtils.setField(internal, "internalSecret", secret);
            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(internal, "validateConfiguration"));
        }
    }
}
