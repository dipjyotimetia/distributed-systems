package com.banking.apigateway.config;

import com.banking.apigateway.filter.AuthenticationFilter;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.timelimiter.TimeLimiterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.gateway.filter.factory.RetryGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.factory.SpringCloudCircuitBreakerResilience4JFilterFactory;
import org.springframework.web.reactive.DispatcherHandler;
import java.time.Duration;
import org.springframework.cloud.gateway.filter.factory.RewritePathGatewayFilterFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.yaml.snakeyaml.Yaml;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class GatewayConfigTest {
    @Test
    void routesBothDisputeApisToTheService() {
        GatewayConfig config = new GatewayConfig();
        config.authFilter = mock(AuthenticationFilter.class);
        ReflectionTestUtils.setField(config, "userServiceUrl", "http://users:8080");
        ReflectionTestUtils.setField(config, "accountsServiceUrl", "http://accounts:8080");
        ReflectionTestUtils.setField(config, "transactionsServiceUrl", "http://transactions:8080");
        ReflectionTestUtils.setField(config, "disputesServiceUrl", "http://disputes:8080");
        ReflectionTestUtils.setField(config, "knowledgeServiceUrl", "http://knowledge:8080");
        ReflectionTestUtils.setField(config, "notificationServiceUrl", "http://notifications:8080");
        ReflectionTestUtils.setField(config, "paymentsServiceUrl", "http://payments:8080");

        try (StaticApplicationContext context = new StaticApplicationContext()) {
            context.getBeanFactory().registerSingleton("pathPredicate",
                    new PathRoutePredicateFactory(new org.springframework.boot.webflux.autoconfigure.WebFluxProperties()));
            context.registerSingleton("rewritePathFilter", RewritePathGatewayFilterFactory.class);
            registerResilienceFactories(context);
            Route route = config.routes(new RouteLocatorBuilder(context)).getRoutes()
                    .filter(candidate -> candidate.getId().equals("disputes-service"))
                    .blockFirst();
            assertNotNull(route);
            assertEquals("http://disputes:8080", route.getUri().toString());
            // auth, circuit breaker, retry (the rate limiter is off in this context)
            assertEquals(3, route.getFilters().size());
            assertEquals(10_000, route.getMetadata().get("response-timeout"));
            assertEquals(2_000, route.getMetadata().get("connect-timeout"));
            for (String path : new String[]{"/api/v1/disputes", "/api/v1/disputes/1",
                    "/api/v1/operations/disputes", "/api/v1/operations/disputes/1/resolve"}) {
                assertTrue(matches(route, path));
            }
            assertFalse(matches(route, "/api/v1/transactions/1"));
            Route knowledge = config.routes(new RouteLocatorBuilder(context)).getRoutes()
                    .filter(candidate -> candidate.getId().equals("knowledge-service"))
                    .blockFirst();
            assertNotNull(knowledge);
            assertEquals("http://knowledge:8080", knowledge.getUri().toString());
            assertTrue(matches(knowledge, "/api/v1/knowledge/documents"));
            assertTrue(matches(knowledge, "/api/v1/knowledge/search"));
            Route notifications = config.routes(new RouteLocatorBuilder(context)).getRoutes()
                    .filter(candidate -> candidate.getId().equals("notification-service"))
                    .blockFirst();
            assertNotNull(notifications);
            assertEquals("http://notifications:8080", notifications.getUri().toString());
            // auth, circuit breaker, retry (the rate limiter is off in this context)
            assertEquals(3, notifications.getFilters().size());
            assertTrue(matches(notifications, "/api/v1/notifications"));
            assertTrue(matches(notifications, "/api/v1/notifications/me"));
            assertFalse(matches(notifications, "/api/v1/health"));
        }
    }

    @Test
    void publicOperationsMatchRoutesAndStayOnTheUnauthenticatedList() throws Exception {
        GatewayConfig config = new GatewayConfig();
        config.authFilter = mock(AuthenticationFilter.class);
        ReflectionTestUtils.setField(config, "userServiceUrl", "http://users:8080");
        ReflectionTestUtils.setField(config, "accountsServiceUrl", "http://accounts:8080");
        ReflectionTestUtils.setField(config, "transactionsServiceUrl", "http://transactions:8080");
        ReflectionTestUtils.setField(config, "disputesServiceUrl", "http://disputes:8080");
        ReflectionTestUtils.setField(config, "knowledgeServiceUrl", "http://knowledge:8080");
        ReflectionTestUtils.setField(config, "notificationServiceUrl", "http://notifications:8080");
        ReflectionTestUtils.setField(config, "paymentsServiceUrl", "http://payments:8080");
        List<Route> routes;
        try (StaticApplicationContext context = new StaticApplicationContext()) {
            context.getBeanFactory().registerSingleton("pathPredicate",
                    new PathRoutePredicateFactory(new org.springframework.boot.webflux.autoconfigure.WebFluxProperties()));
            context.registerSingleton("rewritePathFilter", RewritePathGatewayFilterFactory.class);
            registerResilienceFactories(context);
            routes = config.routes(new RouteLocatorBuilder(context)).getRoutes().collectList().block();
        }
        assertNotNull(routes);
        Path specs = Path.of("").toAbsolutePath();
        while (specs != null && !Files.exists(specs.resolve("contracts/openapi/users.yaml"))) {
            specs = specs.getParent();
        }
        assertNotNull(specs);
        Yaml yaml = new Yaml();
        for (String name : List.of("users.yaml", "accounts.yaml", "transactions.yaml", "disputes.yaml", "payments.yaml", "knowledge.yaml")) {
            Map<String, Object> document = yaml.load(Files.readString(specs.resolve("contracts/openapi").resolve(name)));
            @SuppressWarnings("unchecked")
            Map<String, Object> paths = (Map<String, Object>) document.get("paths");
            for (String path : paths.keySet()) {
                String sample = path.replaceAll("\\{[^}]+}", "1");
                assertTrue(routes.stream().anyMatch(route -> matches(route, sample)), name + " " + sample);
            }
        }
        // notification-service's own /api/v1/health is internal; its customer API goes through the gateway.
        Map<String, Object> notifications = yaml.load(Files.readString(specs.resolve("contracts/openapi/notifications.yaml")));
        @SuppressWarnings("unchecked")
        Map<String, Object> notificationPaths = (Map<String, Object>) notifications.get("paths");
        for (String path : notificationPaths.keySet()) {
            if (path.equals("/api/v1/health")) {
                continue;
            }
            String sample = path.replaceAll("\\{[^}]+}", "1");
            assertTrue(routes.stream().anyMatch(route -> route.getId().equals("notification-service")
                    && matches(route, sample)), "notifications.yaml " + sample);
        }
        assertEquals(List.of(
                "/api/v1/users/register",
                "/api/v1/users/login",
                "/api/v1/users/refresh",
                "/api/v1/users/logout",
                "/api/v1/users/check-username",
                "/api/v1/users/check-email"), RouterValidator.publicEndpoints);
        RouterValidator validator = new RouterValidator();
        for (String path : RouterValidator.publicEndpoints) {
            assertFalse(validator.requiresAuthentication.test(
                    MockServerHttpRequest.get(path).build()));
        }
        assertTrue(validator.requiresAuthentication.test(MockServerHttpRequest.get("/api/v1/accounts").build()));
    }

    @Test
    void longRunningRoutesGetTheirOwnTimeBudget() {
        GatewayConfig config = new GatewayConfig();
        config.authFilter = mock(AuthenticationFilter.class);
        ResilienceProperties resilience = new ResilienceProperties();
        ResilienceProperties.Route statements = new ResilienceProperties.Route();
        statements.setResponseTimeout(Duration.ofSeconds(25));
        resilience.getRoutes().put("accounts-statements", statements);
        config.resilience = resilience;
        ReflectionTestUtils.setField(config, "userServiceUrl", "http://users:8080");
        ReflectionTestUtils.setField(config, "accountsServiceUrl", "http://accounts:8080");
        ReflectionTestUtils.setField(config, "transactionsServiceUrl", "http://transactions:8080");
        ReflectionTestUtils.setField(config, "disputesServiceUrl", "http://disputes:8080");
        ReflectionTestUtils.setField(config, "knowledgeServiceUrl", "http://knowledge:8080");
        ReflectionTestUtils.setField(config, "notificationServiceUrl", "http://notifications:8080");
        try (StaticApplicationContext context = new StaticApplicationContext()) {
            context.getBeanFactory().registerSingleton("pathPredicate",
                    new PathRoutePredicateFactory(new org.springframework.boot.webflux.autoconfigure.WebFluxProperties()));
            context.registerSingleton("rewritePathFilter", RewritePathGatewayFilterFactory.class);
            registerResilienceFactories(context);
            List<Route> routes = config.routes(new RouteLocatorBuilder(context)).getRoutes().collectList().block();
            assertNotNull(routes);
            Route exports = routes.stream().filter(r -> r.getId().equals("accounts-statements")).findFirst().orElseThrow();
            Route accounts = routes.stream().filter(r -> r.getId().equals("accounts-service")).findFirst().orElseThrow();
            assertTrue(exports.getOrder() < accounts.getOrder());
            assertTrue(matches(exports, "/api/v1/accounts/7/export-statement"));
            assertTrue(matches(exports, "/api/v2/accounts/7/statement-jobs/3/download"));
            assertFalse(matches(exports, "/api/v1/accounts/7"));
            assertEquals(25_000, exports.getMetadata().get("response-timeout"));
            assertEquals(10_000, accounts.getMetadata().get("response-timeout"));
        }
    }

    @Test
    void publicPathsMatchExactlyAfterNormalisation() {
        RouterValidator validator = new RouterValidator();
        for (String open : List.of("/api/v1/users/login", "/api/v1/users/login/", "/api/v1/users//login",
                "/api/v1/users/x/../login")) {
            assertFalse(validator.requiresAuthentication.test(MockServerHttpRequest.post(open).build()), open);
        }
        for (String crafted : List.of(
                "/api/v1/accounts/x/users/login",
                "/api/v1/accounts/1/api/v1/users/login",
                "/api/v1/accounts?next=/api/v1/users/login",
                "/api/v1/users/login/../../accounts",
                "/api/v1/users/loginx",
                "/api/v1/users/login/extra",
                "/api/v1/transactions/api/v1/users/register")) {
            assertTrue(validator.requiresAuthentication.test(MockServerHttpRequest.get(crafted).build()), crafted);
        }
    }

    private static void registerResilienceFactories(StaticApplicationContext context) {
        var breakers = new ReactiveResilience4JCircuitBreakerFactory(
                CircuitBreakerRegistry.ofDefaults(), TimeLimiterRegistry.ofDefaults(), null,
                new org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JConfigurationProperties());
        context.getBeanFactory().registerSingleton("circuitBreakerFilter",
                new SpringCloudCircuitBreakerResilience4JFilterFactory(
                        breakers, context.getBeanProvider(DispatcherHandler.class)));
        context.getBeanFactory().registerSingleton("retryFilter", new RetryGatewayFilterFactory());
    }

    private boolean matches(Route route, String path) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path));
        return Boolean.TRUE.equals(Mono.from(route.getPredicate().apply(exchange)).block());
    }
}
