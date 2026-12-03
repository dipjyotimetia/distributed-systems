package com.banking.transactionsservice.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Verifies the short-lived tokens minted by ai-worker for the held-transfer review agent. They are signed with
 * AI_REVIEWER_INTERNAL_SECRET, a key that is neither the customer JWT key nor the openbanking key, and are
 * accepted only for exactly two requests: reading a held transfer's review context and attaching the advisory
 * review. Issuer {@code ai-worker}, audience {@code ai-review-internal}, {@code roles = ["AI_REVIEWER"]} and a
 * lifetime of at most two minutes are required. When the secret is unset, shorter than 32 bytes or equal to the
 * customer JWT secret, no such token is accepted at all.
 */
@Component
public class AiReviewerInternalTokens {
    private static final Logger logger = LoggerFactory.getLogger(AiReviewerInternalTokens.class);

    static final String AUDIENCE = "ai-review-internal";
    static final String ISSUER = "ai-worker";
    static final String ROLE = "AI_REVIEWER";
    static final long MAX_LIFETIME_SECONDS = 120;
    static final long CLOCK_SKEW_SECONDS = 30;

    private static final Pattern REVIEW_CONTEXT = Pattern.compile("^/api/v1/transactions/admin/[0-9]{1,18}/review-context$");
    private static final Pattern AI_REVIEW = Pattern.compile("^/api/v1/transactions/admin/[0-9]{1,18}/ai-review$");

    @Value("${AI_REVIEWER_INTERNAL_SECRET:}")
    private String internalSecret;

    @Value("${jwt.secret:}")
    private String customerSecret;

    /** Warns once at startup about an unusable key. It is optional, so it never fails startup. */
    @PostConstruct
    void validateConfiguration() {
        if (internalSecret == null || internalSecret.isBlank()) {
            return;
        }
        if (internalSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            logger.warn("AI_REVIEWER_INTERNAL_SECRET is shorter than 32 bytes; ai reviewer tokens will be rejected");
        } else if (internalSecret.equals(customerSecret)) {
            logger.warn("AI_REVIEWER_INTERNAL_SECRET equals the customer JWT secret; ai reviewer tokens will be rejected");
        }
    }

    public record Identity(String actor) {}

    static boolean allowed(String method, String path) {
        if (method == null || path == null) {
            return false;
        }
        return ("GET".equals(method) && REVIEW_CONTEXT.matcher(path).matches())
                || ("PUT".equals(method) && AI_REVIEW.matcher(path).matches());
    }

    /**
     * @param method HTTP method
     * @param path   request URI
     */
    public Optional<Identity> verify(String method, String path, String token) {
        if (internalSecret == null || internalSecret.isBlank() || internalSecret.equals(customerSecret)
                || internalSecret.getBytes(StandardCharsets.UTF_8).length < 32 || !allowed(method, path)) {
            return Optional.empty();
        }
        try {
            SecretKey key = Keys.hmacShaKeyFor(internalSecret.getBytes(StandardCharsets.UTF_8));
            Claims claims = Jwts.parser().verifyWith(key).clockSkewSeconds(CLOCK_SKEW_SECONDS)
                    .requireAudience(AUDIENCE).requireIssuer(ISSUER).build()
                    .parseSignedClaims(token).getPayload();
            if (claims.getExpiration() == null || claims.getIssuedAt() == null
                    || !(claims.get("roles") instanceof List<?> roles) || roles.size() != 1
                    || !ROLE.equals(roles.getFirst())) {
                return Optional.empty();
            }
            // Short-lived by construction: reject a long-lived or future-dated token.
            long exp = claims.getExpiration().toInstant().getEpochSecond();
            long iat = claims.getIssuedAt().toInstant().getEpochSecond();
            long now = Instant.now().getEpochSecond();
            if (exp - iat > MAX_LIFETIME_SECONDS || exp - now > MAX_LIFETIME_SECONDS + CLOCK_SKEW_SECONDS
                    || iat - now > CLOCK_SKEW_SECONDS) {
                return Optional.empty();
            }
            String subject = claims.getSubject();
            return Optional.of(new Identity(subject == null || subject.isBlank() ? ISSUER : subject));
        } catch (Exception e) {
            logger.debug("ai reviewer internal token rejected: {}", e.getMessage());
            return Optional.empty();
        }
    }
}
