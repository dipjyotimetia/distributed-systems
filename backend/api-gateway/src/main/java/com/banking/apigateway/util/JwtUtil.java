package com.banking.apigateway.util;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Verifies HS256 access tokens against the current secret ({@code JWT_SECRET}) and, during a
 * key rotation, an optional previous one ({@code JWT_SECRET_PREVIOUS}). Tokens from
 * user-service carry a {@code kid} header (see {@link #keyId}); it picks the key directly.
 * Tokens without a {@code kid} (issued before rotation support) are tried against both keys.
 * A token with a {@code kid} that matches neither key is rejected.
 *
 * <p>Only the gateway understands the previous key. Downstream services still verify with
 * {@code JWT_SECRET} alone, so tokens signed with the previous key stop working there once
 * user-service signs with the new one; see docs/authentication.md for the rollout order.
 */
@Component
public class JwtUtil {

    private static final Pattern KID = Pattern.compile("\"kid\"\\s*:\\s*\"([^\"]+)\"");

    @Value("${jwt.secret}")
    private String secret;

    @Value("${jwt.previous-secret:}")
    private String previousSecret;

    private SecretKey currentKey;
    private SecretKey previousKey;
    private String currentKid;
    private String previousKid;

    @PostConstruct
    public void init() {
        this.currentKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.currentKid = keyId(secret);
        if (previousSecret != null && !previousSecret.isBlank() && !previousSecret.equals(secret)) {
            this.previousKey = Keys.hmacShaKeyFor(previousSecret.getBytes(StandardCharsets.UTF_8));
            this.previousKid = keyId(previousSecret);
        } else {
            this.previousKey = null;
            this.previousKid = null;
        }
    }

    /**
     * Key id of a secret: "k" plus the first 8 hex characters of its SHA-256. user-service
     * derives the same value, so the two sides need no shared kid configuration.
     */
    public static String keyId(String secret) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            return "k" + HexFormat.of().formatHex(digest).substring(0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Claims getAllClaimsFromToken(String token) {
        JwtException failure = null;
        for (SecretKey key : candidateKeys(headerKid(token))) {
            try {
                return Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
            } catch (JwtException e) {
                failure = e;
            }
        }
        throw failure != null ? failure : new JwtException("No signing key matches the token");
    }

    private List<SecretKey> candidateKeys(String kid) {
        if (kid == null) {
            return previousKey == null ? List.of(currentKey) : List.of(currentKey, previousKey);
        }
        if (kid.equals(currentKid)) {
            return List.of(currentKey);
        }
        if (kid.equals(previousKid)) {
            return List.of(previousKey);
        }
        return List.of();
    }

    // The header is read before verification only to choose a key; the signature is still
    // checked against that key, so a forged kid can at worst select a key that then fails.
    private static String headerKid(String token) {
        try {
            int dot = token.indexOf('.');
            if (dot <= 0) {
                return null;
            }
            String header = new String(Base64.getUrlDecoder().decode(token.substring(0, dot)), StandardCharsets.UTF_8);
            Matcher kid = KID.matcher(header);
            return kid.find() ? kid.group(1) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isTokenExpired(String token) {
        return this.getAllClaimsFromToken(token).getExpiration().before(new java.util.Date());
    }

    public boolean isInvalid(String token) {
        try {
            return this.isTokenExpired(token);
        } catch (Exception e) {
            return true;
        }
    }
}
