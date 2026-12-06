package com.banking.apigateway;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Edge protections exercised through the real gateway with a stub downstream: security
 * headers, CORS, per-IP and per-user rate limits answered as problem+json, and request
 * size limits. Redis is replaced by a stub that counts requests per bucket key, so the
 * real RequestRateLimiter filter, key resolvers and routes are what is under test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.rate-limiter.enabled=true",
        "fault.injection.rate=0",
        "management.health.redis.enabled=false",
        "otel.sdk.disabled=true",
        "otel.traces.exporter=none",
        "otel.metrics.exporter=none",
        "otel.logs.exporter=none",
        "jwt.secret=" + EdgeSecurityIntegrationTest.SECRET,
        "gateway.request-limits.default-bytes=1000000",
})
class EdgeSecurityIntegrationTest {

    static final String SECRET = "edge-security-test-secret-key-at-least-32-bytes";
    static final int AUTH_ALLOWED = 3;
    static final int USER_ALLOWED = 2;

    // Requests seen per Redis bucket key, and the order keys were asked for.
    static final Map<String, AtomicInteger> BUCKETS = new ConcurrentHashMap<>();
    static final List<String> KEYS = new CopyOnWriteArrayList<>();

    private static final DisposableServer DOWNSTREAM = HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .route(routes -> routes
                    .post("/api/v1/users/login", (req, res) -> req.receive().then(
                            Mono.from(res.header("Content-Type", "application/json").sendString(Mono.just("{\"ok\":true}")))))
                    .post("/api/v1/users/refresh", (req, res) -> req.receive().then(
                            Mono.from(res.header("Content-Type", "application/json").sendString(Mono.just("{\"ok\":true}")))))
                    .get("/api/v1/users/check-username", (req, res) ->
                            res.header("Content-Type", "application/json").sendString(Mono.just("{\"available\":true}")))
                    .get("/api/v1/accounts/ok", (req, res) ->
                            res.header("Content-Type", "application/json").sendString(Mono.just("{\"ok\":true}")))
                    .post("/api/v1/accounts/upload", (req, res) -> req.receive().then(res.status(204).send()))
                    .post("/api/v1/knowledge/documents", (req, res) -> req.receive().then(res.status(204).send())))
            .bindNow();

    @TestConfiguration
    static class RedisStub {
        @SuppressWarnings({"unchecked", "rawtypes"})
        @Bean
        @Primary
        ReactiveStringRedisTemplate stubRedisTemplate() {
            ReactiveStringRedisTemplate template = mock(ReactiveStringRedisTemplate.class);
            when(template.execute(any(RedisScript.class), anyList(), anyList())).thenAnswer(invocation -> {
                String key = ((List<String>) invocation.getArgument(1)).get(0);
                KEYS.add(key);
                int count = BUCKETS.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
                int allowed = key.contains("auth:") ? AUTH_ALLOWED : key.contains("user:") ? USER_ALLOWED : Integer.MAX_VALUE;
                return Flux.just(List.of(count <= allowed ? 1L : 0L, (long) Math.max(0, allowed - count)));
            });
            return template;
        }
    }

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        String url = "http://127.0.0.1:" + DOWNSTREAM.port();
        for (String service : new String[]{"user-service", "accounts-service", "transactions-service",
                "disputes-service", "knowledge-service"}) {
            registry.add("services." + service + ".url", () -> url);
        }
    }

    @AfterAll
    static void stop() {
        DOWNSTREAM.disposeNow();
    }

    @LocalServerPort
    int port;

    WebClient client;
    String bearer;

    @BeforeEach
    void setUp() {
        BUCKETS.clear();
        KEYS.clear();
        bearer = "Bearer " + Jwts.builder()
                .subject("tester")
                .issuer("banking-user-service")
                .audience().add("banking-api").and()
                .claim("userId", "42")
                .expiration(new Date(System.currentTimeMillis() + 600_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)))
                .compact();
        client = WebClient.builder().baseUrl("http://127.0.0.1:" + port).build();
    }

    // ---- security headers -------------------------------------------------------------

    @Test
    void responsesCarrySecurityHeadersAndHstsOnlyOverHttps() {
        var plain = send(client.get().uri("/api/v1/accounts/ok").header("Authorization", bearer));
        assertEquals(200, plain.status());
        assertEquals("nosniff", plain.headers().getFirst("X-Content-Type-Options"));
        assertEquals("DENY", plain.headers().getFirst("X-Frame-Options"));
        assertEquals("no-referrer", plain.headers().getFirst("Referrer-Policy"));
        assertEquals("default-src 'none'; frame-ancestors 'none'", plain.headers().getFirst("Content-Security-Policy"));
        assertEquals("no-store", plain.headers().getFirst("Cache-Control"));
        assertNull(plain.headers().getFirst("Strict-Transport-Security"));

        var proxied = send(client.get().uri("/api/v1/accounts/ok")
                .header("Authorization", bearer).header("X-Forwarded-Proto", "https"));
        assertEquals("max-age=31536000; includeSubDomains", proxied.headers().getFirst("Strict-Transport-Security"));
    }

    @Test
    void gatewayGeneratedRejectionsAlsoCarryTheHeaders() {
        var unauthenticated = send(client.get().uri("/api/v1/accounts/ok"));
        assertEquals(401, unauthenticated.status());
        assertEquals("nosniff", unauthenticated.headers().getFirst("X-Content-Type-Options"));
    }

    // ---- CORS -------------------------------------------------------------------------

    @Test
    void preflightFromAnAllowedOriginEchoesThatOriginWithCredentials() {
        var response = send(client.options().uri("/api/v1/accounts/ok")
                .header("Origin", "http://localhost:3000")
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "authorization,idempotency-key"));
        assertEquals(200, response.status());
        assertEquals("http://localhost:3000", response.headers().getFirst("Access-Control-Allow-Origin"));
        assertEquals("true", response.headers().getFirst("Access-Control-Allow-Credentials"));
        String allowedHeaders = response.headers().getFirst("Access-Control-Allow-Headers");
        assertTrue(allowedHeaders.toLowerCase().contains("authorization"), allowedHeaders);
        assertFalse(allowedHeaders.contains("*"), allowedHeaders);
    }

    @Test
    void preflightFromAnotherOriginIsRefused() {
        var response = send(client.options().uri("/api/v1/accounts/ok")
                .header("Origin", "https://evil.example")
                .header("Access-Control-Request-Method", "GET"));
        assertEquals(403, response.status());
        assertNull(response.headers().getFirst("Access-Control-Allow-Origin"));
    }

    @Test
    void preflightWithADisallowedHeaderIsRefused() {
        var response = send(client.options().uri("/api/v1/accounts/ok")
                .header("Origin", "http://localhost:3000")
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "x-custom-thing"));
        assertEquals(403, response.status());
    }

    // ---- rate limiting ----------------------------------------------------------------

    @Test
    void loginIsLimitedPerClientIpAndRejectedAsProblemJson() {
        for (int i = 0; i < AUTH_ALLOWED; i++) {
            assertEquals(200, login("203.0.113.9").status(), "attempt " + (i + 1));
        }
        var limited = login("203.0.113.9");
        assertEquals(429, limited.status());
        assertTrue(limited.headers().getContentType().isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON),
                String.valueOf(limited.headers().getContentType()));
        assertTrue(limited.body().contains("\"status\":429"), limited.body());
        assertTrue(limited.body().contains("\"code\":\"RATE_LIMITED\""), limited.body());
        assertTrue(Integer.parseInt(limited.headers().getFirst("Retry-After")) >= 1);
        assertEquals("nosniff", limited.headers().getFirst("X-Content-Type-Options"));

        // Another client IP has its own bucket.
        assertEquals(200, login("198.51.100.4").status());
        assertTrue(KEYS.stream().anyMatch(k -> k.contains("auth:203.0.113.9")), KEYS.toString());
        assertTrue(KEYS.stream().anyMatch(k -> k.contains("auth:198.51.100.4")), KEYS.toString());
    }

    @Test
    void theClientIpIsTheEntryTheNearestProxyAppended() {
        // A client can prepend entries to X-Forwarded-For; only the rightmost is trusted.
        for (int i = 0; i < AUTH_ALLOWED; i++) {
            login("1.1." + i + ".1, 203.0.113.9");
        }
        assertEquals(429, login("9.9.9.9, 203.0.113.9").status());
    }

    @Test
    void availabilityLookupsUseTheirOwnBucket() {
        for (int i = 0; i < AUTH_ALLOWED; i++) {
            login("203.0.113.9");
        }
        assertEquals(429, login("203.0.113.9").status(), "the login bucket for this IP is spent");
        var lookup = send(client.get().uri("/api/v1/users/check-username?username=x")
                .header("X-Forwarded-For", "203.0.113.9"));
        assertEquals(200, lookup.status());
        assertTrue(KEYS.stream().anyMatch(k -> k.contains("lookup:203.0.113.9")), KEYS.toString());
    }

    @Test
    void refreshHasItsOwnBucketSeparateFromLogin() {
        for (int i = 0; i < AUTH_ALLOWED; i++) {
            login("203.0.113.9");
        }
        assertEquals(429, login("203.0.113.9").status(), "the login bucket for this IP is spent");
        for (int i = 0; i < AUTH_ALLOWED + 2; i++) {
            var refresh = send(client.post().uri("/api/v1/users/refresh")
                    .header("X-Forwarded-For", "203.0.113.9").contentType(MediaType.APPLICATION_JSON).bodyValue("{}"));
            assertEquals(200, refresh.status(), "refresh " + (i + 1));
        }
        assertTrue(KEYS.stream().anyMatch(k -> k.contains("refresh:203.0.113.9")), KEYS.toString());
    }

    @Test
    void authenticatedRoutesAreLimitedPerUser() {
        for (int i = 0; i < USER_ALLOWED; i++) {
            assertEquals(200, send(client.get().uri("/api/v1/accounts/ok").header("Authorization", bearer)).status());
        }
        var limited = send(client.get().uri("/api/v1/accounts/ok").header("Authorization", bearer));
        assertEquals(429, limited.status());
        assertTrue(limited.body().contains("\"code\":\"RATE_LIMITED\""), limited.body());
        assertTrue(KEYS.stream().anyMatch(k -> k.contains("user:42")), KEYS.toString());
    }

    // ---- request size -----------------------------------------------------------------

    @Test
    void oversizedBodiesAreRejectedWithAProblemBeforeTheyReachTheService() {
        var response = send(client.post().uri("/api/v1/accounts/upload")
                .header("Authorization", bearer)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue(new byte[1_100_000]));
        assertEquals(413, response.status());
        assertTrue(response.body().contains("\"code\":\"PAYLOAD_TOO_LARGE\""), response.body());
    }

    @Test
    void bodiesWithinTheLimitPassAndDocumentUploadsGetTheLargerLimit() {
        assertEquals(204, send(client.post().uri("/api/v1/accounts/upload")
                .header("Authorization", bearer)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue(new byte[900_000])).status());
        assertEquals(204, send(client.post().uri("/api/v1/knowledge/documents")
                .header("Authorization", bearer)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue(new byte[1_100_000])).status());
    }

    // ---- helpers ----------------------------------------------------------------------

    private Response login(String forwardedFor) {
        return send(client.post().uri("/api/v1/users/login")
                .header("X-Forwarded-For", forwardedFor)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"usernameOrEmail\":\"a\",\"password\":\"b\"}"));
    }

    private Response send(WebClient.RequestHeadersSpec<?> request) {
        return request.exchangeToMono(response -> response.bodyToMono(String.class).defaultIfEmpty("")
                        .map(body -> new Response(response.statusCode().value(), response.headers().asHttpHeaders(), body)))
                .block(Duration.ofSeconds(10));
    }

    record Response(int status, HttpHeaders headers, String body) {}
}
