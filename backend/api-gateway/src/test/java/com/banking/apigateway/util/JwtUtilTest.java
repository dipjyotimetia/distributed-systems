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
        var builder = Jwts.builder()
                .subject("alice")
                .claim("userId", "42")
                .expiration(new Date(System.currentTimeMillis() + ttlMillis));
        if (kid != null) {
            builder.header().keyId(kid);
        }
        return builder.signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8))).compact();
    }

    @Test
    void keyIdIsThePrefixedSha256PrefixUserServiceAlsoComputes() {
        // Pinned in user-service-tests as well (TokenTests.KeyIdMatchesTheGatewayDerivation).
        assertEquals("k2bb80d53", JwtUtil.keyId("secret"));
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
}
