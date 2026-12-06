package com.banking.transactionsservice.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaymentComplianceServiceTest {

    private HttpServer server;
    private PaymentComplianceService service;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.start();

        service = new PaymentComplianceService();
        ReflectionTestUtils.setField(service, "complyApiKey", "test-key");
        ReflectionTestUtils.setField(service, "complyBaseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        service.init();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void verifyTransferComplianceRequiresReviewForUnknownRisk() {
        respondWith("""
                {"content":{"data":{"risk_level":"unknown","total_matches":0}},"status":"success"}""");

        RuntimeException exception = assertThrows(RuntimeException.class, () ->
                service.verifyTransferCompliance(1L, 2L));

        assertTrue(exception.getMessage().contains("Compliance screening requires review"));
    }

    @Test
    void verifyTransferComplianceAllowsLowRiskWithNoMatches() {
        respondWith("""
                {"content":{"data":{"risk_level":"low","total_matches":0}},"status":"success"}""");

        assertDoesNotThrow(() -> service.verifyTransferCompliance(1L, 2L));
    }

    @Test
    void withoutAProviderTheLocalRuleApprovesUnlistedAccounts() {
        PaymentComplianceService local = new PaymentComplianceService();
        ReflectionTestUtils.setField(local, "blockedAccounts", "13, 99");
        local.init();

        assertDoesNotThrow(() -> local.verifyTransferCompliance(1L, 2L));
        assertThrows(RuntimeException.class, () -> local.verifyTransferCompliance(13L, 2L));
        assertThrows(RuntimeException.class, () -> local.verifyTransferCompliance(1L, 99L));
    }

    @Test
    void withoutProviderUrlsNoNotificationIsSent() {
        PaymentComplianceService local = new PaymentComplianceService();
        local.init();
        assertDoesNotThrow(() -> local.notifyProviders(1L, "TRANSFER", 10.0));
    }

    @Test
    void configuredProvidersAreNotifiedWithoutAPlaceholderKey() throws Exception {
        java.util.concurrent.CountDownLatch calls = new java.util.concurrent.CountDownLatch(3);
        java.util.List<String> auth = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        for (String path : new String[]{"/v1/payment_intents", "/v2/checkout/orders", "/searches"}) {
            server.createContext(path, exchange -> {
                auth.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                exchange.sendResponseHeaders(201, -1);
                exchange.close();
                calls.countDown();
            });
        }
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        ReflectionTestUtils.setField(service, "stripeUrl", base + "/v1/payment_intents");
        ReflectionTestUtils.setField(service, "paypalUrl", base + "/v2/checkout/orders");

        service.notifyProviders(7L, "DEPOSIT", 10.0);

        assertTrue(calls.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(auth.contains("Token test-key"));
        assertTrue(auth.stream().filter("null"::equals).count() == 2, auth.toString());
    }

    private void respondWith(String body) {
        server.createContext("/searches", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }
}
