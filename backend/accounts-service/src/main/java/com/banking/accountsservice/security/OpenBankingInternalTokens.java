package com.banking.accountsservice.security;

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
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Verifies the read-only tokens minted by openbanking-service for a consenting
 * customer. They are signed with OPENBANKING_INTERNAL_SECRET, a key that is not the
 * customer JWT key, and are accepted only for an explicit allowlist of read
 * requests, and only when issued by openbanking-service with the read-only role and a
 * lifetime of at most two minutes. When the secret is unset (or equals the customer JWT secret, or is too
 * short) no such token is accepted at all.
 */
@Component
public class OpenBankingInternalTokens {
    private static final Logger logger = LoggerFactory.getLogger(OpenBankingInternalTokens.class);

    static final String AUDIENCE = "openbanking-internal";
    static final String ISSUER = "openbanking-service";
    static final String ROLE = "OPENBANKING_READ";
    static final long MAX_LIFETIME_SECONDS = 120;
    static final long CLOCK_SKEW_SECONDS = 30;
    public static final String GRPC = "GRPC";

    // Exactly the reads openbanking-service performs: the account list, the exact
    // balance of one owned account, and the gRPC GetAccount ownership check that
    // transactions-service makes with the forwarded token.
    private static final String ACCOUNTS = "/api/v1/accounts";
    private static final Pattern BALANCES = Pattern.compile("/api/v2/accounts/[1-9][0-9]*/balances");
    private static final String GET_ACCOUNT = "/ledger.v1.AccountLedger/GetAccount";

    @Value("${OPENBANKING_INTERNAL_SECRET:}")
    private String internalSecret;

    @Value("${jwt.secret:}")
    private String customerSecret;

    /** Warns once at startup about an unusable second key. It is optional, so it never fails startup. */
    @PostConstruct
    void validateConfiguration() {
        if (internalSecret == null || internalSecret.isBlank()) {
            return;
        }
        if (internalSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            logger.warn("OPENBANKING_INTERNAL_SECRET is shorter than 32 bytes; openbanking tokens will be rejected");
        } else if (internalSecret.equals(customerSecret)) {
            logger.warn("OPENBANKING_INTERNAL_SECRET equals the customer JWT secret; openbanking tokens will be rejected");
        }
    }

    public record Identity(Long userId, String actor) {}

    static boolean allowed(String method, String path) {
        if ("GET".equals(method)) {
            return ACCOUNTS.equals(path) || BALANCES.matcher(path).matches();
        }
        return GRPC.equals(method) && GET_ACCOUNT.equals(path);
    }

    /**
     * @param method HTTP method, or "GRPC" for a gRPC call
     * @param path   request URI, or "/package.Service/Method" for gRPC
     */
    public Optional<Identity> verify(String method, String path, String token) {
        if (internalSecret == null || internalSecret.isBlank() || internalSecret.equals(customerSecret)
                || internalSecret.getBytes(StandardCharsets.UTF_8).length < 32 || !allowed(method, path)) {
            return Optional.empty();
        }
        try {
            SecretKey key = Keys.hmacShaKeyFor(internalSecret.getBytes(StandardCharsets.UTF_8));
            Claims claims = Jwts.parser().verifyWith(key).requireAudience(AUDIENCE).requireIssuer(ISSUER).build()
                    .parseSignedClaims(token).getPayload();
            if (claims.getExpiration() == null || claims.getIssuedAt() == null || claims.get("act") == null
                    || !ROLE.equals(claims.get("roles"))) {
                return Optional.empty();
            }
            // Short-lived by construction: reject a long-lived or future-dated token.
            long exp = claims.getExpiration().toInstant().getEpochSecond();
            long iat = claims.getIssuedAt().toInstant().getEpochSecond();
            long now = Instant.now().getEpochSecond();
            if (exp - iat > MAX_LIFETIME_SECONDS || exp - now > MAX_LIFETIME_SECONDS || iat - now > CLOCK_SKEW_SECONDS) {
                return Optional.empty();
            }
            Object raw = claims.get("userId");
            long userId = raw instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(raw));
            if (userId < 1) {
                return Optional.empty();
            }
            return Optional.of(new Identity(userId, claims.getSubject()));
        } catch (Exception e) {
            logger.debug("openbanking internal token rejected: {}", e.getMessage());
            return Optional.empty();
        }
    }
}
