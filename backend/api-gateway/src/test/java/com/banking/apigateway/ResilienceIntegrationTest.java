package com.banking.apigateway;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives real requests through the gateway to a stub downstream and checks the
 * resilience rules: GETs are retried and POSTs are not, a failing service opens its
 * breaker, a slow one times out, and every failure comes back as a problem JSON body.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.rate-limiter.enabled=false",
        "fault.injection.rate=0",
        "management.health.redis.enabled=false",
        "otel.sdk.disabled=true",
        "otel.traces.exporter=none",
        "otel.metrics.exporter=none",
        "otel.logs.exporter=none",
        "jwt.secret=" + ResilienceIntegrationTest.SECRET,
        "gateway.resilience.first-backoff=5ms",
        "gateway.resilience.max-backoff=10ms",
        "gateway.resilience.response-timeout=500ms",
        "gateway.resilience.circuit-breaker.sliding-window-size=4",
        "gateway.resilience.circuit-breaker.minimum-number-of-calls=4",
        "gateway.resilience.circuit-breaker.wait-duration-in-open-state=60s",
})
class ResilienceIntegrationTest {

    static final String SECRET = "resilience-test-secret-key-at-least-32-bytes-long";

    private static final Map<String, AtomicInteger> HITS = new ConcurrentHashMap<>();
    private static final DisposableServer DOWNSTREAM = HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .route(routes -> routes
                    .get("/api/v1/accounts/ok", (req, res) -> {
                        count("GET ok");
                        return res.header("Content-Type", "application/json").sendString(Mono.just("{\"ok\":true}"));
                    })
                    .get("/api/v1/accounts/flaky", (req, res) -> {
                        count("GET flaky");
                        return res.status(503).send();
                    })
                    .post("/api/v1/accounts/flaky", (req, res) -> {
                        count("POST flaky");
                        return req.receive().then(res.status(503).send());
                    })
                    .get("/api/v1/accounts/broken", (req, res) -> {
                        count("GET broken");
                        return res.status(500).sendString(Mono.just("{\"error\":\"bug\"}"));
                    })
                    .get("/api/v1/accounts/slow", (req, res) -> {
                        count("GET slow");
                        return Mono.delay(Duration.ofSeconds(3)).then(res.status(200).send());
                    })
                    .post("/api/v1/disputes", (req, res) -> {
                        count("POST disputes");
                        return req.receive().then(res.status(502).send());
                    }))
            .bindNow();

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

    @Autowired
    ReactiveResilience4JCircuitBreakerFactory breakers;

    @Autowired
    MeterRegistry meters;

    WebClient client;

    @BeforeEach
    void setUp() {
        HITS.clear();
        // Each test starts with closed breakers so failures in one cannot open another's.
        breakers.getCircuitBreakerRegistry().getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        String token = Jwts.builder()
                .subject("tester")
                .issuer("banking-user-service")
                .audience().add("banking-api").and()
                .claim("userId", "42")
                .expiration(new Date(System.currentTimeMillis() + 600_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)))
                .compact();
        client = WebClient.builder()
                .baseUrl("http://127.0.0.1:" + port)
                .defaultHeader("Authorization", "Bearer " + token)
                .build();
    }

    @Test
    void healthyCallsPassThrough() {
        var response = exchange(client.get().uri("/api/v1/accounts/ok"));
        assertEquals(200, response.status());
        assertEquals("{\"ok\":true}", response.body());
        assertEquals(1, hits("GET ok"));
    }

    @Test
    void getIsRetriedTwiceThenAnswersWithAProblem() {
        var response = exchange(client.get().uri("/api/v1/accounts/flaky"));
        assertEquals(503, response.status());
        assertEquals(3, hits("GET flaky"), "one attempt plus two retries");
        assertTrue(response.contentType().startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE), response.contentType());
        assertTrue(response.body().contains("\"code\":\"UPSTREAM_UNAVAILABLE\""), response.body());
        assertTrue(response.body().contains("\"route\":\"accounts-service\""), response.body());
    }

    @Test
    void postIsNeverRetried() {
        var response = exchange(client.post().uri("/api/v1/accounts/flaky")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}"));
        assertEquals(503, response.status());
        assertEquals(1, hits("POST flaky"));
    }

    @Test
    void anInternalErrorIsAnAnswerNotAnOutage() {
        var response = exchange(client.get().uri("/api/v1/accounts/broken"));
        assertEquals(500, response.status());
        assertEquals(1, hits("GET broken"));
        assertEquals("{\"error\":\"bug\"}", response.body());
    }

    @Test
    void aSlowServiceTimesOutWith504() {
        long started = System.nanoTime();
        var response = exchange(client.get().uri("/api/v1/accounts/slow"));
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        assertEquals(HttpStatus.GATEWAY_TIMEOUT.value(), response.status(), response.body());
        assertTrue(response.body().contains("\"code\":\"UPSTREAM_TIMEOUT\""), response.body());
        assertTrue(took.compareTo(Duration.ofSeconds(3)) < 0, "gave up after " + took);
    }

    @Test
    void repeatedFailuresOpenTheBreakerAndStopCallingTheService() {
        for (int i = 0; i < 4; i++) {
            assertEquals(503, exchange(client.post().uri("/api/v1/disputes")
                    .contentType(MediaType.APPLICATION_JSON).bodyValue("{}")).status());
        }
        assertEquals(4, hits("POST disputes"));
        CircuitBreaker breaker = breakers.getCircuitBreakerRegistry().circuitBreaker("disputes-service");
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());

        var shortCircuited = exchange(client.post().uri("/api/v1/disputes")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}"));
        assertEquals(503, shortCircuited.status());
        assertEquals(4, hits("POST disputes"), "an open breaker does not call the service");
        assertTrue(shortCircuited.body().contains("\"route\":\"disputes-service\""), shortCircuited.body());

        assertNotNull(meters.find("resilience4j.circuitbreaker.state")
                .tag("name", "disputes-service").tag("state", "open").gauge());
    }

    private Response exchange(WebClient.RequestHeadersSpec<?> request) {
        return request.exchangeToMono(response -> response.bodyToMono(String.class).defaultIfEmpty("")
                        .map(body -> new Response(response.statusCode().value(),
                                response.headers().contentType().map(Object::toString).orElse(""), body)))
                .block(Duration.ofSeconds(10));
    }

    private static void count(String key) {
        HITS.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
    }

    private static int hits(String key) {
        AtomicInteger n = HITS.get(key);
        return n == null ? 0 : n.get();
    }

    record Response(int status, String contentType, String body) {}
}
