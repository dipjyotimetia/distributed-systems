package com.banking.transactionsservice.client;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Optional;

/**
 * Reads a customer's legal name from user-service, for the payee name check and for telling a customer who paid them.
 * The request carries a one-minute token signed with CUSTOMER_LOOKUP_SECRET, a key used for nothing else. The name is
 * a courtesy, never a condition for moving money: with no key, or when user-service does not answer, it is empty.
 */
@Component
public class CustomerDirectory {
    private static final Logger logger = LoggerFactory.getLogger(CustomerDirectory.class);
    static final String AUDIENCE = "customer-lookup";
    static final String ISSUER = "transactions-service";
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    private final RestClient users;
    private final String secret;

    public CustomerDirectory(RestClient.Builder builder, @Value("${users.service.url}") String baseUrl,
                             @Value("${CUSTOMER_LOOKUP_SECRET:}") String secret) {
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
        requests.setReadTimeout(TIMEOUT);
        this.users = builder.clone().baseUrl(baseUrl).requestFactory(requests).build();
        this.secret = secret;
        if (secret.isBlank()) {
            logger.info("CUSTOMER_LOOKUP_SECRET is not set: payee names cannot be checked");
        } else if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("CUSTOMER_LOOKUP_SECRET must be at least 32 bytes");
        }
    }

    public Optional<String> nameOf(long userId) {
        if (secret.isBlank()) {
            return Optional.empty();
        }
        try {
            Map<?, ?> body = users.get().uri("/internal/v1/customers/{id}/name", userId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(userId)).retrieve().body(Map.class);
            return body != null && body.get("legalName") instanceof String name && !name.isBlank()
                    ? Optional.of(name) : Optional.empty();
        } catch (RestClientException failure) {
            logger.warn("Customer name lookup failed: {}", failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private String token(long userId) {
        Instant now = Instant.now();
        return Jwts.builder().issuer(ISSUER).audience().add(AUDIENCE).and().subject(String.valueOf(userId))
                .issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256).compact();
    }
}
