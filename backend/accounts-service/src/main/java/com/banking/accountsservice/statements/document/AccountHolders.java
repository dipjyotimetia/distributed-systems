package com.banking.accountsservice.statements.document;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * The name and postal address printed on a statement, read from user-service with the customer's own token. A
 * statement is still produced without them when user-service does not answer or the customer has not given them.
 */
@Component
public class AccountHolders {
    private static final Logger logger = LoggerFactory.getLogger(AccountHolders.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final RestClient users;

    public AccountHolders(@Value("${users.service.url}") String baseUrl) {
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
        requests.setReadTimeout(TIMEOUT);
        users = RestClient.builder().baseUrl(baseUrl).requestFactory(requests).build();
    }

    /** Lines of the address block, name first. */
    public List<String> addressBlock(String authorization) {
        if (authorization == null) {
            return List.of();
        }
        try {
            Map<?, ?> body = users.get().uri("/api/v1/users/profile")
                    .header(HttpHeaders.AUTHORIZATION, authorization).retrieve().body(Map.class);
            return body == null || !(body.get("data") instanceof Map<?, ?> profile) ? List.of() : Stream.of(
                    text(profile, "legalName"),
                    text(profile, "addressLine1"),
                    String.join(" ", Stream.of("locality", "region", "postalCode").map(key -> text(profile, key))
                            .filter(Objects::nonNull).toList())
            ).filter(line -> line != null && !line.isBlank()).toList();
        } catch (RestClientException failure) {
            logger.warn("Statement holder lookup failed: {}", failure.getClass().getSimpleName());
            return List.of();
        }
    }

    private static String text(Map<?, ?> profile, String key) {
        return profile.get(key) instanceof String value && !value.isBlank() ? value.strip() : null;
    }
}
