package com.banking.accountsservice.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Verifies the read-only tokens minted by openbanking-service for a consenting
 * customer. They are signed with OPENBANKING_INTERNAL_SECRET, a key that is not the
 * customer JWT key, and are accepted only for an explicit allowlist of read
 * requests. When the secret is unset (or equals the customer JWT secret, or is too
 * short) no such token is accepted at all.
 */
@Component
public class OpenBankingInternalTokens {
    private static final Logger logger = LoggerFactory.getLogger(OpenBankingInternalTokens.class);

    static final String AUDIENCE = "openbanking-internal";
    public static final String GRPC = "GRPC";

    // Exactly the reads openbanking-service performs: the account list, one account
    // (the ownership check of the transactions query is a gRPC GetAccount, below).
    private static final Pattern ACCOUNT_BY_ID = Pattern.compile("^/api/v1/accounts/[0-9]+$");
    private static final String ACCOUNTS = "/api/v1/accounts";
    private static final String GET_ACCOUNT = "/ledger.v1.AccountLedger/GetAccount";

    @Value("${OPENBANKING_INTERNAL_SECRET:}")
    private String internalSecret;

    @Value("${jwt.secret:}")
    private String customerSecret;

    public record Identity(Long userId, String actor) {}

    static boolean allowed(String method, String path) {
        if ("GET".equals(method)) {
            return ACCOUNTS.equals(path) || ACCOUNT_BY_ID.matcher(path).matches();
        }
        return GRPC.equals(method) && GET_ACCOUNT.equals(path);
    }

    /**
     * @param method HTTP method, or "GRPC" for a gRPC call
     * @param path   request URI, or "/package.Service/Method" for gRPC
     */
    public Optional<Identity> verify(String method, String path, String token) {
        if (internalSecret == null || internalSecret.isBlank() || internalSecret.equals(customerSecret)
                || !allowed(method, path)) {
            return Optional.empty();
        }
        try {
            SecretKey key = Keys.hmacShaKeyFor(internalSecret.getBytes(StandardCharsets.UTF_8));
            Claims claims = Jwts.parser().verifyWith(key).requireAudience(AUDIENCE).build()
                    .parseSignedClaims(token).getPayload();
            if (claims.getExpiration() == null || claims.get("act") == null) {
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
