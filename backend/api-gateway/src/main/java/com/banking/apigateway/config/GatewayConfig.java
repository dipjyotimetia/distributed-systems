package com.banking.apigateway.config;

import com.banking.apigateway.controller.FallbackController;
import com.banking.apigateway.filter.AuthenticationFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.GatewayFilterSpec;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.route.builder.UriSpec;
import org.springframework.cloud.gateway.support.ipresolver.XForwardedRemoteAddressResolver;
import org.springframework.cloud.gateway.support.RouteMetadataUtils;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.concurrent.TimeoutException;

@Configuration
@EnableConfigurationProperties(RateLimitProperties.class)
public class GatewayConfig {

    @Autowired
    AuthenticationFilter authFilter;

    @Autowired(required = false)
    ResilienceProperties resilience = new ResilienceProperties();

    @Autowired(required = false)
    RateLimitProperties rateLimit = new RateLimitProperties();

    // Rate limiting is backed by Redis. It can be disabled (e.g. in tests or
    // environments without Redis) so the gateway still routes without a Redis backend.
    @Value("${gateway.rate-limiter.enabled:true}")
    private boolean rateLimiterEnabled;

    @Value("${services.user-service.url}")
    private String userServiceUrl;

    @Value("${services.accounts-service.url}")
    private String accountsServiceUrl;

    @Value("${services.transactions-service.url}")
    private String transactionsServiceUrl;

    @Value("${services.disputes-service.url}")
    private String disputesServiceUrl;

    @Value("${services.knowledge-service.url}")
    private String knowledgeServiceUrl;

    @Value("${services.notification-service.url:http://notification-service:8080}")
    private String notificationServiceUrl;

    @Value("${services.payments-service.url:}")
    private String paymentsServiceUrl;

    // Customer consent endpoints of openbanking-service. The recipient-facing
    // /cds-au/** endpoints are deliberately not routed: recipients bring their own tokens.
    @Value("${services.openbanking-service.url:}")
    private String openbankingServiceUrl;

    // Three Redis token buckets. The user bucket is the primary RateLimiter, which the stock
    // RequestRateLimiter filter factory autowires; the others are set explicitly on their routes.
    @Bean
    @Primary
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "gateway.rate-limiter.enabled", havingValue = "true", matchIfMissing = true)
    public RedisRateLimiter redisRateLimiter() {
        return limiter(rateLimit.getUser());
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "gateway.rate-limiter.enabled", havingValue = "true", matchIfMissing = true)
    public RedisRateLimiter authRateLimiter() {
        return limiter(rateLimit.getAuth());
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "gateway.rate-limiter.enabled", havingValue = "true", matchIfMissing = true)
    public RedisRateLimiter lookupRateLimiter() {
        return limiter(rateLimit.getLookup());
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "gateway.rate-limiter.enabled", havingValue = "true", matchIfMissing = true)
    public RedisRateLimiter refreshRateLimiter() {
        return limiter(rateLimit.getRefresh());
    }

    private static RedisRateLimiter limiter(RateLimitProperties.Limit limit) {
        return new RedisRateLimiter(limit.getReplenishRate(), limit.getBurstCapacity(), limit.getRequestedTokens());
    }

    // Per-user key: the user id from the JWT, which AuthenticationFilter validated and wrote
    // to X-User-Id (overwriting anything the client sent).
    @Bean
    @Primary
    public KeyResolver userKeyResolver() {
        return exchange -> {
            var principal = exchange.getRequest().getHeaders().getFirst("X-User-Id");
            return Mono.just("user:" + (principal != null ? principal : "anonymous"));
        };
    }

    // Public routes have no user yet, so they are limited per client IP. The bucket prefix
    // keeps the login and lookup buckets apart, because the limiter's Redis key is built
    // from the resolved key alone.
    @Bean
    public KeyResolver authKeyResolver() {
        return ipKeyResolver("auth");
    }

    @Bean
    public KeyResolver refreshKeyResolver() {
        return ipKeyResolver("refresh");
    }

    @Bean
    public KeyResolver lookupKeyResolver() {
        return ipKeyResolver("lookup");
    }

    private KeyResolver ipKeyResolver(String bucket) {
        int trusted = rateLimit.getTrustedProxies();
        var forwarded = trusted > 0 ? XForwardedRemoteAddressResolver.maxTrustedIndex(trusted) : null;
        return exchange -> {
            InetSocketAddress address = forwarded != null
                    ? forwarded.resolve(exchange)
                    : exchange.getRequest().getRemoteAddress();
            String ip = address == null || address.getAddress() == null
                    ? "unknown" : address.getAddress().getHostAddress();
            return Mono.just(bucket + ":" + ip);
        };
    }

    @Bean
    public RouteLocator routes(RouteLocatorBuilder builder) {
        var routes = builder.routes()
                // API Gateway health check route
                .route("api-gateway-health", r -> r.path("/api/v1/healthz")
                        .filters(f -> f.rewritePath("/api/v1/healthz", "/api/v1/health"))
                        .uri("http://localhost:8080"))
                // Health check routes (no authentication required). They stay outside the
                // circuit breakers so they always report the service's real state.
                .route("user-service-health", r -> r.path("/api/v1/user-service/health")
                        .filters(f -> f.rewritePath("/api/v1/user-service/health", "/actuator/health"))
                        .uri(userServiceUrl))
                .route("accounts-service-health", r -> r.path("/api/v1/accounts-service/health")
                        .filters(f -> f.rewritePath("/api/v1/accounts-service/health", "/actuator/health"))
                        .uri(accountsServiceUrl))
                .route("transactions-service-health", r -> r.path("/api/v1/transactions-service/health")
                        .filters(f -> f.rewritePath("/api/v1/transactions-service/health", "/actuator/health"))
                        .uri(transactionsServiceUrl))
                // Main API routes with authentication, rate limiting and resilience
                // Public identity routes are limited per client IP; login and token routes
                // are stricter than the availability lookups.
                .route("user-service-auth", r -> r.order(-1)
                        .path("/api/v1/users/login", "/api/v1/users/register")
                        .filters(f -> publicRoute("user-service-auth", f, Bucket.AUTH))
                        .uri(userServiceUrl))
                // Refresh and logout have their own, larger bucket (see RateLimitProperties).
                .route("user-service-refresh", r -> r.order(-1)
                        .path("/api/v1/users/refresh", "/api/v1/users/logout")
                        .filters(f -> publicRoute("user-service-refresh", f, Bucket.REFRESH))
                        .uri(userServiceUrl))
                .route("user-service-lookup", r -> r.order(-1)
                        .path("/api/v1/users/check-username", "/api/v1/users/check-email")
                        .filters(f -> publicRoute("user-service-lookup", f, Bucket.LOOKUP))
                        .uri(userServiceUrl))
                .route("user-service", r -> r.path("/api/v1/users/**")
                        .filters(f -> protectedRoute("user-service", f))
                        .uri(userServiceUrl))
                // Synchronous statement exports and downloads can take longer than the rest
                // of the accounts API, so they get their own route and time budget.
                .route("accounts-statements", r -> r.order(-1)
                        .path("/api/v1/accounts/*/export-statement",
                                "/api/v1/accounts/*/statement-jobs/*/download",
                                "/api/v2/accounts/*/statement-jobs/*/download")
                        .filters(f -> protectedRoute("accounts-statements", f))
                        .uri(accountsServiceUrl))
                // /api/v1/admin/ledger/** is ROLE_ADMIN; accounts-service enforces the role, the gateway the JWT.
                .route("accounts-service", r -> r.path("/api/v1/accounts/**", "/api/v2/accounts/**",
                                "/api/v1/admin/ledger/**")
                        .filters(f -> protectedRoute("accounts-service", f))
                        .uri(accountsServiceUrl))
                .route("transactions-service", r -> r.path("/api/v1/transactions/**", "/api/v1/movements", "/api/v1/movements/**")
                        .filters(f -> protectedRoute("transactions-service", f))
                        .uri(transactionsServiceUrl))
                .route("disputes-service", r -> r.path("/api/v1/disputes/**", "/api/v1/operations/disputes/**")
                        .filters(f -> protectedRoute("disputes-service", f))
                        .uri(disputesServiceUrl))
                .route("knowledge-service", r -> r.path("/api/v1/knowledge/**")
                        .filters(f -> protectedRoute("knowledge-service", f))
                        .uri(knowledgeServiceUrl))
                // The signed-in customer's notification feed (read-only; notification-service
                // re-validates the JWT and scopes results to the caller).
                .route("notification-service", r -> r.path("/api/v1/notifications", "/api/v1/notifications/**")
                        .filters(f -> protectedRoute("notification-service", f))
                        .uri(notificationServiceUrl));
        if (paymentsServiceUrl != null && !paymentsServiceUrl.isBlank()) {
            routes.route("payments-service", r -> r.path("/api/v1/payments", "/api/v1/payments/**", "/api/v1/operations/payments/**")
                    .filters(f -> protectedRoute("payments-service", f))
                    .uri(paymentsServiceUrl));
        }
        if (openbankingServiceUrl != null && !openbankingServiceUrl.isBlank()) {
            routes.route("openbanking-service", r -> r.path("/api/v1/openbanking/**")
                    .filters(f -> protectedRoute("openbanking-service", f))
                    .uri(openbankingServiceUrl));
        }
        return routes.build();
    }

    // Authentication, then the per-user rate limit, then resilience. Rejected and
    // throttled requests never reach the downstream, so they never count against its breaker.
    private UriSpec protectedRoute(String routeId, GatewayFilterSpec f) {
        f.filter(authFilter);
        if (rateLimiterEnabled) {
            f.requestRateLimiter(c -> c.setRateLimiter(redisRateLimiter()).setKeyResolver(userKeyResolver()));
        }
        return resilient(routeId, f);
    }

    // AuthenticationFilter lets the public paths through; the per-IP limit stands in for the user limit.
    private enum Bucket { AUTH, REFRESH, LOOKUP }

    private UriSpec publicRoute(String routeId, GatewayFilterSpec f, Bucket bucket) {
        f.filter(authFilter);
        if (rateLimiterEnabled) {
            f.requestRateLimiter(c -> {
                switch (bucket) {
                    case AUTH -> c.setRateLimiter(authRateLimiter()).setKeyResolver(authKeyResolver());
                    case REFRESH -> c.setRateLimiter(refreshRateLimiter()).setKeyResolver(refreshKeyResolver());
                    case LOOKUP -> c.setRateLimiter(lookupRateLimiter()).setKeyResolver(lookupKeyResolver());
                }
            });
        }
        return resilient(routeId, f);
    }

    // A circuit breaker per route wraps a retry that only ever repeats GET and HEAD.
    // The gateway never retries a write: a POST that timed out may already have been
    // applied, and only the caller, holding its Idempotency-Key, can safely send it again.
    UriSpec resilient(String routeId, GatewayFilterSpec f) {
        return f
                .circuitBreaker(c -> c.setName(routeId)
                        .setFallbackUri("forward:" + FallbackController.PATH + "/" + routeId)
                        .setStatusCodes(Set.of("502", "503", "504")))
                .retry(c -> c.setRetries(resilience.getRetries())
                        .setMethods(HttpMethod.GET, HttpMethod.HEAD)
                        .setSeries()
                        .setStatuses(HttpStatus.BAD_GATEWAY, HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.GATEWAY_TIMEOUT)
                        .setExceptions(IOException.class, TimeoutException.class)
                        .setBackoff(resilience.getFirstBackoff(), resilience.getMaxBackoff(), 2))
                .metadata(RouteMetadataUtils.CONNECT_TIMEOUT_ATTR, (int) resilience.getConnectTimeout().toMillis())
                .metadata(RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, (int) resilience.responseTimeoutFor(routeId).toMillis());
    }
}
