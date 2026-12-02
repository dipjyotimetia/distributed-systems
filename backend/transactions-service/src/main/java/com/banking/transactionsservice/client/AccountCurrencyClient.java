package com.banking.transactionsservice.client;

import com.banking.transactionsservice.service.CodedProblemException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves an account's currency through the accounts HTTP API with the caller's own JWT (the ledger
 * gRPC {@code GetAccount} does not return it). Account currency does not change, so successes are
 * cached. Lookups are only made on the interactive request path; held transactions persist the result.
 */
@Component
public class AccountCurrencyClient {
    private final RestClient accounts;
    private final Map<Long, String> cache = new ConcurrentHashMap<>();

    public AccountCurrencyClient(RestClient.Builder builder, @Value("${accounts.service.url}") String baseUrl) {
        this.accounts = builder.baseUrl(baseUrl).build();
    }

    /**
     * @throws ResponseStatusException 404 when the caller cannot see the account
     * @throws CodedProblemException   503 {@code ACCOUNT_CURRENCY_UNAVAILABLE} when it cannot be determined
     */
    public String currencyOf(long accountId, HttpServletRequest request) {
        String cached = cache.get(accountId);
        if (cached != null) return cached;
        String authorization = request == null ? null : request.getHeader(HttpHeaders.AUTHORIZATION);
        try {
            var spec = accounts.get().uri("/api/v1/accounts/{id}", accountId);
            if (authorization != null) spec = spec.header(HttpHeaders.AUTHORIZATION, authorization);
            @SuppressWarnings("unchecked")
            Map<String, Object> body = spec.retrieve().body(Map.class);
            Object currency = body == null ? null : body.get("currency");
            if (!(currency instanceof String code) || !code.matches("[A-Z]{3}")) {
                throw unavailable(null);
            }
            cache.put(accountId, code);
            return code;
        } catch (HttpClientErrorException.NotFound | HttpClientErrorException.Forbidden notVisible) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found");
        } catch (RestClientException failure) {
            throw unavailable(failure);
        }
    }

    private static CodedProblemException unavailable(Throwable cause) {
        return new CodedProblemException(HttpStatus.SERVICE_UNAVAILABLE, "ACCOUNT_CURRENCY_UNAVAILABLE",
                "The account currency could not be determined; retry shortly", cause);
    }
}
