package com.banking.apigateway.util;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Verifies HS256 access tokens against the current secret ({@code JWT_SECRET}) and, during a
 * key rotation, an optional previous one ({@code JWT_SECRET_PREVIOUS}). Tokens from
 * user-service carry a {@code kid} header (see {@link #keyId}); it picks the key directly.
 * Tokens without a {@code kid} (issued before rotation support) are tried against both keys.
 * A token with a {@code kid} that matches neither key is rejected. Every token must also carry
 * the configured issuer ({@code JWT_ISSUER}) and audience ({@code JWT_AUDIENCE}) that
 * user-service stamps on the tokens it issues.
 *
 * <p>Only the gateway understands the previous key. Downstream services still verify with
 * {@code JWT_SECRET} alone, so tokens signed with the previous key stop working there once
 * user-service signs with the new one; see docs/authentication.md for the rollout order.
 */
@Component
public class JwtUtil {

    private static final Logger log = LoggerFactory.getLogger(JwtUtil.class);

    /** Secrets published in the repo's compose and Kubernetes manifests: fine for a demo, never for production. */
    static final Set<String> KNOWN_DEFAULT_SECRETS = Set.of(
            "banking-app-super-secret-key-change-this-in-production-256-bit");

    private static final Pattern KID = Pattern.compile("\"kid\"\\s*:\\s*\"([^\"]+)\"");

    @Value("${jwt.secret}")
    private String secret;

    @Value("${jwt.previous-secret:}")
    private String previousSecret;

    /** Optional explicit key ids (JWT_KID / JWT_KID_PREVIOUS); blank derives them from the secrets. */
    @Value("${jwt.kid:}")
    private String configuredKid;

    @Value("${jwt.previous-kid:}")
    private String configuredPreviousKid;

    @Value("${jwt.require-non-default-secret:false}")
    private boolean requireNonDefaultSecret;

    /** Required {@code iss} claim; user-service issues tokens with the same value. */
    @Value("${jwt.issuer:banking-user-service}")
    private String issuer = "banking-user-service";

    /** Required {@code aud} claim; user-service issues tokens with the same value. */
    @Value("${jwt.audience:banking-api}")
    private String audience = "banking-api";

    private SecretKey currentKey;
    private SecretKey previousKey;
    private String currentKid;
    private String previousKid;

    @PostConstruct
    public void init() {
        requireStrong("JWT_SECRET", secret);
        if (isBlank(issuer) || isBlank(audience)) {
            throw new IllegalStateException("JWT_ISSUER and JWT_AUDIENCE must not be blank");
        }
        boolean hasPrevious = previousSecret != null && !previousSecret.isBlank() && !previousSecret.equals(secret);
        if (hasPrevious) {
            requireStrong("JWT_SECRET_PREVIOUS", previousSecret);
        }
        warnOnDefault("JWT_SECRET", secret);
        if (hasPrevious) {
            warnOnDefault("JWT_SECRET_PREVIOUS", previousSecret);
        }

        this.currentKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.currentKid = isBlank(configuredKid) ? keyId(secret) : configuredKid.trim();
        if (hasPrevious) {
            this.previousKey = Keys.hmacShaKeyFor(previousSecret.getBytes(StandardCharsets.UTF_8));
            this.previousKid = isBlank(configuredPreviousKid) ? keyId(previousSecret) : configuredPreviousKid.trim();
        } else {
            this.previousKey = null;
            this.previousKid = null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void requireStrong(String name, String value) {
        if (value == null || value.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException(name + " must be at least 32 bytes (256 bits) for HS256");
        }
    }

    private void warnOnDefault(String name, String value) {
        if (!KNOWN_DEFAULT_SECRETS.contains(value)) {
            return;
        }
        if (requireNonDefaultSecret) {
            throw new IllegalStateException(name + " is a published demo secret and JWT_REQUIRE_NON_DEFAULT_SECRET=true");
        }
        log.warn("{} is the published demo secret, so anyone can mint tokens. Set a private value and "
                + "JWT_REQUIRE_NON_DEFAULT_SECRET=true outside local demos.", name);
    }

    /**
     * Key id of a secret: "k" plus the first 8 hex characters of HMAC-SHA256(key = secret,
     * message = "jwt-kid"). user-service derives the same value, so the two sides need no
     * shared kid configuration.
     */
    public static String keyId(String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal("jwt-kid".getBytes(StandardCharsets.UTF_8));
            return "k" + HexFormat.of().formatHex(digest).substring(0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public Claims getAllClaimsFromToken(String token) {
        JwtException failure = null;
        for (SecretKey key : candidateKeys(headerKid(token))) {
            try {
                return Jwts.parser().verifyWith(key)
                        .requireIssuer(issuer.trim())
                        .requireAudience(audience.trim())
                        .build().parseSignedClaims(token).getPayload();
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
