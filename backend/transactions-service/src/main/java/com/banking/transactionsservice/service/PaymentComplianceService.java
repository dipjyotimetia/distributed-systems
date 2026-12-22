package com.banking.transactionsservice.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Transfer compliance screening and the post-completion provider notifications. Every external provider is
 * opt-in: nothing is called unless its URL is configured, and no API key has a default.
 *
 * <ul>
 *   <li>Screening ({@link #verifyTransferCompliance}): with {@code payment.comply.base-url} set, the provider's
 *       {@code POST /searches} decides (no matches and risk "low" passes; anything else, or no usable answer,
 *       throws). Unset, a deterministic local rule applies: a transfer from or to an account listed in
 *       {@code payment.comply.blocked-accounts} needs review (throws); every other transfer passes.</li>
 *   <li>Notifications ({@link #notifyProviders}): asynchronous, best effort, one request per configured
 *       provider (Stripe, PayPal, and a compliance search for the transaction). They never fail the caller.</li>
 * </ul>
 */
@Service
public class PaymentComplianceService {

    private static final Logger logger = LoggerFactory.getLogger(PaymentComplianceService.class);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${payment.stripe.api-key:}")
    private String stripeApiKey = "";

    @Value("${payment.stripe.url:}")
    private String stripeUrl = "";

    @Value("${payment.paypal.access-token:}")
    private String paypalAccessToken = "";

    @Value("${payment.paypal.url:}")
    private String paypalUrl = "";

    @Value("${payment.comply.api-key:}")
    private String complyApiKey = "";

    @Value("${payment.comply.base-url:}")
    private String complyBaseUrl = "";

    @Value("${payment.comply.blocked-accounts:}")
    private String blockedAccounts = "";

    private HttpClient httpClient;

    @PostConstruct
    void init() {
        httpClient = HttpClient.newBuilder()
                .connectTimeout(REQUEST_TIMEOUT)
                .build();
        logger.info("Transfer compliance screening: {}; provider notifications: stripe={}, paypal={}, comply={}",
                configured(complyBaseUrl) ? "external provider" : "local rule",
                configured(stripeUrl), configured(paypalUrl), configured(complyBaseUrl));
    }

    /** Best-effort, asynchronous notifications to the configured providers after a completed transaction. */
    public void notifyProviders(Long transactionId, String transactionType, Double amount) {
        if (configured(stripeUrl)) {
            send(stripeRequest(amount), "Stripe", transactionId);
        }
        if (configured(paypalUrl)) {
            send(paypalRequest(amount), "PayPal", transactionId);
        }
        if (configured(complyBaseUrl)) {
            send(complyRequest("Transaction " + transactionId), "Compliance", transactionId);
        }
    }

    public void verifyTransferCompliance(Long fromAccountId, Long toAccountId) {
        if (!configured(complyBaseUrl)) {
            verifyLocally(fromAccountId, toAccountId);
            return;
        }
        screen("Transfer " + fromAccountId + " to " + toAccountId);
    }

    /**
     * Screens a payment leaving the bank. The provider is searched by the payee's name; the local rule refuses a
     * blocked source account or destination, written as in {@code PAYMENT_COMPLY_BLOCKED_ACCOUNTS}.
     */
    public void verifyPayeeCompliance(Long fromAccountId, String payeeName, String destination) {
        if (!configured(complyBaseUrl)) {
            refuseBlocked(String.valueOf(fromAccountId), destination);
            return;
        }
        screen(payeeName);
    }

    private void screen(String searchTerm) {
        HttpRequest request = complyRequest(searchTerm);

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            logger.info("Compliance response: status={}", response.statusCode());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeException("Compliance screening unavailable");
            }

            JsonNode data = objectMapper.readTree(response.body()).path("content").path("data");
            if (!data.path("total_matches").isIntegralNumber() || !data.path("risk_level").isTextual()) {
                throw new IllegalStateException("Incomplete compliance decision");
            }
            int totalMatches = data.path("total_matches").asInt();
            String riskLevel = data.path("risk_level").asText("unknown");
            if (totalMatches > 0 || !"low".equalsIgnoreCase(riskLevel)) {
                throw new RuntimeException("Compliance screening requires review");
            }
        } catch (IOException e) {
            throw new RuntimeException("Unable to parse compliance screening response", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Compliance screening interrupted", e);
        }
    }

    /** Local rule: refuse transfers touching a blocked (sanctioned) account, approve the rest. */
    private void verifyLocally(Long fromAccountId, Long toAccountId) {
        refuseBlocked(String.valueOf(fromAccountId), String.valueOf(toAccountId));
    }

    private void refuseBlocked(String source, String destination) {
        Set<String> blocked = Arrays.stream(blockedAccounts == null ? new String[0] : blockedAccounts.split(","))
                .map(String::trim).filter(value -> !value.isEmpty()).collect(Collectors.toSet());
        if (blocked.contains(source) || blocked.contains(destination)) {
            throw new RuntimeException("Compliance screening requires review");
        }
    }

    private void send(HttpRequest request, String provider, Long transactionId) {
        CompletableFuture<Void> call = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenAccept(resp -> logger.info("{} response for tx {}: status={}", provider, transactionId,
                        resp.statusCode()));
        call.exceptionally(ex -> {
            logger.warn("{} call failed for tx {}: {}", provider, transactionId, ex.getMessage());
            return null;
        });
    }

    private HttpRequest stripeRequest(Double amount) {
        String body = "amount=" + amount.intValue() + "&currency=usd&payment_method_types[]=card";
        return authorized(HttpRequest.newBuilder()
                .uri(URI.create(stripeUrl))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)), "Bearer ", stripeApiKey);
    }

    private HttpRequest paypalRequest(Double amount) {
        String body = """
                {"intent":"CAPTURE","purchase_units":[{"amount":{"currency_code":"USD","value":"%s"}}]}"""
                .formatted(String.format("%.2f", amount));
        return authorized(HttpRequest.newBuilder()
                .uri(URI.create(paypalUrl))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)), "Bearer ", paypalAccessToken);
    }

    private HttpRequest complyRequest(String searchTerm) {
        String body = """
                {"search_term":"%s","search_type":"individual","fuzziness":0.6}"""
                .formatted(searchTerm);
        return authorized(HttpRequest.newBuilder()
                .uri(URI.create(complyBaseUrl.replaceAll("/$", "") + "/searches"))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)), "Token ", complyApiKey);
    }

    /** Sends the credential only when one is configured; there is no placeholder key. */
    private static HttpRequest authorized(HttpRequest.Builder builder, String scheme, String credential) {
        if (configured(credential)) {
            builder.header("Authorization", scheme + credential);
        }
        return builder.build();
    }

    private static boolean configured(String value) {
        return value != null && !value.isBlank();
    }
}
