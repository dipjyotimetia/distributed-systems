package com.banking.apigateway.util;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtUtilTest {

    private static final String CURRENT = "current-secret-that-is-at-least-32-bytes-long";
    private static final String PREVIOUS = "previous-secret-that-is-at-least-32-bytes-long";
    private static final String OTHER = "unrelated-secret-that-is-at-least-32-bytes-long";

    private static JwtUtil util(String secret, String previous) {
        JwtUtil util = new JwtUtil();
        ReflectionTestUtils.setField(util, "secret", secret);
        ReflectionTestUtils.setField(util, "previousSecret", previous);
        util.init();
        return util;
    }

    private static String token(String secret, String kid, long ttlMillis) {
        return token(secret, kid, ttlMillis, "banking-user-service", "banking-api");
    }

    private static String token(String secret, String kid, long ttlMillis, String issuer, String audience) {
        var builder = Jwts.builder()
                .subject("alice")
                .claim("userId", "42")
                .expiration(new Date(System.currentTimeMillis() + ttlMillis));
        if (kid != null) {
            builder.header().keyId(kid);
        }
        if (issuer != null) {
            builder.issuer(issuer);
        }
        if (audience != null) {
            builder.audience().add(audience).and();
        }
        return builder.signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8))).compact();
    }

    @Test
    void keyIdIsThePrefixedHmacPrefixUserServiceAlsoComputes() {
        // Pinned in user-service-tests as well (TokenTests.KeyIdMatchesTheGatewayDerivation).
        assertEquals("k0bbe6423", JwtUtil.keyId("secret"));
    }

    @Test
    void configuredKidsOverrideTheDerivedOnes() {
        JwtUtil util = new JwtUtil();
        ReflectionTestUtils.setField(util, "secret", CURRENT);
        ReflectionTestUtils.setField(util, "previousSecret", PREVIOUS);
        ReflectionTestUtils.setField(util, "configuredKid", "2026-12");
        ReflectionTestUtils.setField(util, "configuredPreviousKid", "2026-06");
        util.init();
        assertFalse(util.isInvalid(token(CURRENT, "2026-12", 60_000)));
        assertFalse(util.isInvalid(token(PREVIOUS, "2026-06", 60_000)));
        assertTrue(util.isInvalid(token(CURRENT, JwtUtil.keyId(CURRENT), 60_000)));
    }

    @Test
    void secretsUnder32BytesFailFast() {
        assertThrows(IllegalStateException.class, () -> util("too-short", ""));
        assertThrows(IllegalStateException.class, () -> util(CURRENT, "too-short"));
    }

    @Test
    void theDemoSecretIsAcceptedUnlessNonDefaultIsRequired() {
        String demo = "banking-app-super-secret-key-change-this-in-production-256-bit";
        assertFalse(util(demo, "").isInvalid(token(demo, JwtUtil.keyId(demo), 60_000)));

        JwtUtil strict = new JwtUtil();
        ReflectionTestUtils.setField(strict, "secret", demo);
        ReflectionTestUtils.setField(strict, "previousSecret", "");
        ReflectionTestUtils.setField(strict, "requireNonDefaultSecret", true);
        assertThrows(IllegalStateException.class, strict::init);
    }

    @Test
    void acceptsTokensSignedWithTheCurrentKey() {
        JwtUtil util = util(CURRENT, "");
        String token = token(CURRENT, JwtUtil.keyId(CURRENT), 60_000);
        assertFalse(util.isInvalid(token));
        assertEquals("42", util.getAllClaimsFromToken(token).get("userId"));
    }

    @Test
    void acceptsTokensSignedWithThePreviousKeyOnlyWhileItIsConfigured() {
        String oldToken = token(PREVIOUS, JwtUtil.keyId(PREVIOUS), 60_000);
        assertFalse(util(CURRENT, PREVIOUS).isInvalid(oldToken));
        assertTrue(util(CURRENT, "").isInvalid(oldToken));
        assertTrue(util(CURRENT, null).isInvalid(oldToken));
    }

    @Test
    void tokensWithoutAKidAreTriedAgainstBothKeys() {
        JwtUtil util = util(CURRENT, PREVIOUS);
        assertFalse(util.isInvalid(token(CURRENT, null, 60_000)));
        assertFalse(util.isInvalid(token(PREVIOUS, null, 60_000)));
        assertTrue(util.isInvalid(token(OTHER, null, 60_000)));
    }

    @Test
    void aKidThatMatchesNeitherKeyIsRejectedEvenWithAValidSignature() {
        JwtUtil util = util(CURRENT, PREVIOUS);
        String token = token(CURRENT, "k-unknown", 60_000);
        assertTrue(util.isInvalid(token));
        assertThrows(io.jsonwebtoken.JwtException.class, () -> util.getAllClaimsFromToken(token));
    }

    @Test
    void aKidNamingTheOtherKeyDoesNotLetASignatureFromTheWrongKeyThrough() {
        JwtUtil util = util(CURRENT, PREVIOUS);
        // Signed with the unrelated key but claiming to be the previous key.
        assertTrue(util.isInvalid(token(OTHER, JwtUtil.keyId(PREVIOUS), 60_000)));
    }

    @Test
    void rejectsExpiredAndMalformedTokens() {
        JwtUtil util = util(CURRENT, PREVIOUS);
        assertTrue(util.isInvalid(token(CURRENT, JwtUtil.keyId(CURRENT), -60_000)));
        assertTrue(util.isInvalid("not-a-jwt"));
        assertTrue(util.isInvalid(""));
    }

    @Test
    void tokensMustCarryTheConfiguredIssuerAndAudience() {
        JwtUtil util = util(CURRENT, "");
        String kid = JwtUtil.keyId(CURRENT);
        assertFalse(util.isInvalid(token(CURRENT, kid, 60_000, "banking-user-service", "banking-api")));
        assertTrue(util.isInvalid(token(CURRENT, kid, 60_000, null, "banking-api")));
        assertTrue(util.isInvalid(token(CURRENT, kid, 60_000, "banking-user-service", null)));
        assertTrue(util.isInvalid(token(CURRENT, kid, 60_000, "someone-else", "banking-api")));
        assertTrue(util.isInvalid(token(CURRENT, kid, 60_000, "banking-user-service", "openbanking-internal")));
    }

    @Test
    void issuerAndAudienceAreConfigurable() {
        JwtUtil util = new JwtUtil();
        ReflectionTestUtils.setField(util, "secret", CURRENT);
        ReflectionTestUtils.setField(util, "previousSecret", "");
        ReflectionTestUtils.setField(util, "issuer", "issuer-x");
        ReflectionTestUtils.setField(util, "audience", "aud-x");
        util.init();
        String kid = JwtUtil.keyId(CURRENT);
        assertFalse(util.isInvalid(token(CURRENT, kid, 60_000, "issuer-x", "aud-x")));
        assertTrue(util.isInvalid(token(CURRENT, kid, 60_000, "banking-user-service", "banking-api")));
    }

    @Test
    void aMissingSecretFailsFast() {
        assertThrows(IllegalStateException.class, () -> util(null, ""));
    }
}
