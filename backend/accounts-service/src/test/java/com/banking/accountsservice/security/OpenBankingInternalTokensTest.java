package com.banking.accountsservice.security;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;

class OpenBankingInternalTokensTest {
    private static final String PATH = "/api/v1/accounts";
    private static final String CUSTOMER_KEY = "synthetic-accounts-service-test-signing-key";
    private static final String INTERNAL_KEY = "synthetic-openbanking-internal-test-signing-key";
    private final JwtTokenUtil tokens = new JwtTokenUtil();
    private final OpenBankingInternalTokens internal = new OpenBankingInternalTokens();
    private final JwtRequestFilter filter = new JwtRequestFilter();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(tokens, "jwtSecret", CUSTOMER_KEY);
        ReflectionTestUtils.setField(internal, "customerSecret", CUSTOMER_KEY);
        ReflectionTestUtils.setField(internal, "internalSecret", INTERNAL_KEY);
        ReflectionTestUtils.setField(filter, "jwtTokenUtil", tokens);
        ReflectionTestUtils.setField(filter, "internalTokens", internal);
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

    @Test
    void acceptsTheAllowlistedGetAsTheConsentingCustomerWithAReadOnlyRole() throws Exception {
        String token = internalToken(7L, "openbanking-internal", true, Instant.now().plusSeconds(60), INTERNAL_KEY);
        assertTrue(authenticated("GET", "/api/v1/accounts", token));
        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertEquals(7L, ((UserAuthenticationDetails) auth.getDetails()).getUserId());
        assertEquals("openbanking:rcp_x", auth.getName());
        assertEquals("ROLE_OPENBANKING_READ", auth.getAuthorities().iterator().next().getAuthority());
        assertFalse(authenticated("GET", "/api/v1/accounts/42", token));
    }

    @Test
    void rejectsWritesAndOtherPaths() throws Exception {
        String token = internalToken(7L, "openbanking-internal", true, Instant.now().plusSeconds(60), INTERNAL_KEY);
        assertFalse(authenticated("POST", "/api/v1/accounts", token));
        assertFalse(authenticated("PUT", "/api/v1/accounts/42", token));
        assertFalse(authenticated("DELETE", "/api/v1/accounts/42", token));
        assertFalse(authenticated("GET", "/api/v1/accounts/42/balance", token));
        assertTrue(authenticated("GET", "/api/v2/accounts/42/balances", token));
        assertFalse(authenticated("GET", "/api/v2/accounts/0/balances", token));
        assertFalse(authenticated("GET", "/api/v2/accounts/42/balances/extra", token));
        assertFalse(authenticated("GET", "/api/v1/accounts/summary", token));
        assertFalse(authenticated("GET", "/api/v1/accounts/42/statement-jobs", token));
        assertFalse(authenticated("GET", "/api/v2/accounts/42/statement-jobs", token));
    }

    @Test
    void rejectsEverythingWhenTheSecretIsUnsetOrUnsafe() throws Exception {
        String token = internalToken(7L, "openbanking-internal", true, Instant.now().plusSeconds(60), INTERNAL_KEY);
        ReflectionTestUtils.setField(internal, "internalSecret", "");
        assertFalse(authenticated("GET", "/api/v1/accounts", token));
        ReflectionTestUtils.setField(internal, "internalSecret", null);
        assertFalse(authenticated("GET", "/api/v1/accounts", token));
        // Equal to the customer key: the second key is not accepted.
        ReflectionTestUtils.setField(internal, "internalSecret", CUSTOMER_KEY);
        assertTrue(internal.verify("GET", "/api/v1/accounts",
                internalToken(7L, "openbanking-internal", true, Instant.now().plusSeconds(60), CUSTOMER_KEY)).isEmpty());
        // Too short for HS256.
        ReflectionTestUtils.setField(internal, "internalSecret", "short");
        assertTrue(internal.verify("GET", "/api/v1/accounts", token).isEmpty());
    }

    @Test
    void rejectsBadTokens() throws Exception {
        Instant ok = Instant.now().plusSeconds(60);
        assertFalse(authenticated("GET", "/api/v1/accounts", internalToken(7L, "someone-else", true, ok, INTERNAL_KEY)));
        assertFalse(authenticated("GET", "/api/v1/accounts", internalToken(7L, "openbanking-internal", false, ok, INTERNAL_KEY)));
        assertFalse(authenticated("GET", "/api/v1/accounts", internalToken(7L, "openbanking-internal", true, Instant.now().minusSeconds(60), INTERNAL_KEY)));
        assertFalse(authenticated("GET", "/api/v1/accounts", internalToken(7L, "openbanking-internal", true, ok, INTERNAL_KEY + "-other")));
        assertFalse(authenticated("GET", "/api/v1/accounts", internalToken(0L, "openbanking-internal", true, ok, INTERNAL_KEY)));
        assertFalse(authenticated("GET", "/api/v1/accounts", "garbage"));
    }

    @Test
    void requiresIssuerIssuedAtRoleAndShortLifetime() throws Exception {
        Instant now = Instant.now();
        Instant ok = now.plusSeconds(60);
        assertFalse(authenticated("GET", PATH, internalToken(7L, "openbanking-internal", true, ok, INTERNAL_KEY, "someone-else", now, "OPENBANKING_READ")));
        assertFalse(authenticated("GET", PATH, internalToken(7L, "openbanking-internal", true, ok, INTERNAL_KEY, null, now, "OPENBANKING_READ")));
        assertFalse(authenticated("GET", PATH, internalToken(7L, "openbanking-internal", true, ok, INTERNAL_KEY, "openbanking-service", null, "OPENBANKING_READ")));
        assertFalse(authenticated("GET", PATH, internalToken(7L, "openbanking-internal", true, ok, INTERNAL_KEY, "openbanking-service", now, "USER")));
        assertFalse(authenticated("GET", PATH, internalToken(7L, "openbanking-internal", true, ok, INTERNAL_KEY, "openbanking-service", now, null)));
        // Lifetime over two minutes, whether measured from iat or from now.
        assertFalse(authenticated("GET", PATH, internalToken(7L, "openbanking-internal", true, now.plusSeconds(300), INTERNAL_KEY, "openbanking-service", now, "OPENBANKING_READ")));
        assertFalse(authenticated("GET", PATH, internalToken(7L, "openbanking-internal", true, now.plusSeconds(300), INTERNAL_KEY, "openbanking-service", now.plusSeconds(200), "OPENBANKING_READ")));
        // Issued in the future beyond the skew allowance.
        assertFalse(authenticated("GET", PATH, internalToken(7L, "openbanking-internal", true, now.plusSeconds(200), INTERNAL_KEY, "openbanking-service", now.plusSeconds(150), "OPENBANKING_READ")));
        assertTrue(authenticated("GET", PATH, internalToken(7L, "openbanking-internal", true, now.plusSeconds(120), INTERNAL_KEY, "openbanking-service", now, "OPENBANKING_READ")));
    }

    @Test
    void startupValidationWarnsButNeverFails() {
        for (String secret : new String[] {null, "", "short", CUSTOMER_KEY, INTERNAL_KEY}) {
            ReflectionTestUtils.setField(internal, "internalSecret", secret);
            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(internal, "validateConfiguration"));
        }
    }

    @Test
    void customerJwtsKeepWorking() throws Exception {
        String customer = Jwts.builder().subject("customer").claim("userId", 9L).claim("roles", "USER")
                .expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(CUSTOMER_KEY.getBytes(StandardCharsets.UTF_8))).compact();
        assertTrue(authenticated("POST", "/api/v1/accounts", customer));
        assertEquals("ROLE_USER", SecurityContextHolder.getContext().getAuthentication().getAuthorities().iterator().next().getAuthority());
    }

    @Test
    void ledgerGetAccountIsTheOnlyAllowedGrpcMethod() {
        String token = internalToken(7L, "openbanking-internal", true, Instant.now().plusSeconds(60), INTERNAL_KEY);
        assertEquals(7L, internal.verify("GRPC", "/ledger.v1.AccountLedger/GetAccount", token).orElseThrow().userId());
        assertTrue(internal.verify("GRPC", "/ledger.v1.AccountLedger/ApplyMovement", token).isEmpty());
        assertTrue(internal.verify("GRPC", "/ledger.v1.AccountLedger/Reserve", token).isEmpty());
        assertTrue(internal.verify("GET", "/ledger.v1.AccountLedger/GetAccount", token).isEmpty());
    }

    private static String internalToken(long userId, String audience, boolean withActor, Instant expiration, String key) {
        return internalToken(userId, audience, withActor, expiration, key, "openbanking-service", Instant.now(), "OPENBANKING_READ");
    }

    private static String internalToken(long userId, String audience, boolean withActor, Instant expiration, String key,
                                        String issuer, Instant issuedAt, String roles) {
        var builder = Jwts.builder().subject("openbanking:rcp_x").audience().add(audience).and()
                .claim("userId", userId).claim("roles", roles).expiration(Date.from(expiration));
        if (issuer != null) {
            builder.issuer(issuer);
        }
        if (issuedAt != null) {
            builder.issuedAt(Date.from(issuedAt));
        }
        if (withActor) {
            builder.claim("act", Map.of("sub", "rcp_x"));
        }
        return builder.signWith(Keys.hmacShaKeyFor(key.getBytes(StandardCharsets.UTF_8))).compact();
    }
}
