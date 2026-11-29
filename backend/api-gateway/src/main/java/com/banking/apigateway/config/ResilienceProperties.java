package com.banking.apigateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Timeouts, retries and circuit breaker settings for proxied routes.
 *
 * <p>Budgets are set from the edge inward: the frontend gives up after 30 s, so the
 * gateway's slowest route stays under that, and ordinary routes get 10 s, which is
 * above the 4 s gRPC deadlines the services use for their own downstream calls.
 */
@ConfigurationProperties(prefix = "gateway.resilience")
public class ResilienceProperties {

    /** TCP connect timeout to a downstream service. */
    private Duration connectTimeout = Duration.ofSeconds(2);

    /** Time to wait for a downstream response before answering 504. */
    private Duration responseTimeout = Duration.ofSeconds(10);

    /** Retries for GET and HEAD only, on connect errors and 502/503/504. */
    private int retries = 2;

    private Duration firstBackoff = Duration.ofMillis(100);

    private Duration maxBackoff = Duration.ofMillis(500);

    private final CircuitBreaker circuitBreaker = new CircuitBreaker();

    /** Per-route overrides, keyed by route id. */
    private Map<String, Route> routes = new HashMap<>();

    public Duration responseTimeoutFor(String routeId) {
        Route route = routes.get(routeId);
        return route != null && route.getResponseTimeout() != null ? route.getResponseTimeout() : responseTimeout;
    }

    /**
     * Upper bound for one call through the circuit breaker, including every retry and
     * backoff. The HTTP client timeout fires first; this only stops a hung call.
     */
    public Duration timeLimitFor(String routeId) {
        Duration attempts = responseTimeoutFor(routeId).plus(connectTimeout).multipliedBy(retries + 1L);
        return attempts.plus(maxBackoff.multipliedBy(retries)).plusSeconds(1);
    }

    public Duration getConnectTimeout() { return connectTimeout; }
    public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
    public Duration getResponseTimeout() { return responseTimeout; }
    public void setResponseTimeout(Duration responseTimeout) { this.responseTimeout = responseTimeout; }
    public int getRetries() { return retries; }
    public void setRetries(int retries) { this.retries = retries; }
    public Duration getFirstBackoff() { return firstBackoff; }
    public void setFirstBackoff(Duration firstBackoff) { this.firstBackoff = firstBackoff; }
    public Duration getMaxBackoff() { return maxBackoff; }
    public void setMaxBackoff(Duration maxBackoff) { this.maxBackoff = maxBackoff; }
    public CircuitBreaker getCircuitBreaker() { return circuitBreaker; }
    public Map<String, Route> getRoutes() { return routes; }
    public void setRoutes(Map<String, Route> routes) { this.routes = routes; }

    public static class Route {
        private Duration responseTimeout;

        public Duration getResponseTimeout() { return responseTimeout; }
        public void setResponseTimeout(Duration responseTimeout) { this.responseTimeout = responseTimeout; }
    }

    public static class CircuitBreaker {
        /** Calls in the sliding window used to compute the failure rate. */
        private int slidingWindowSize = 20;
        /** Calls needed before the failure rate is evaluated at all. */
        private int minimumNumberOfCalls = 10;
        /** Percentage of failed calls that opens the breaker. */
        private float failureRateThreshold = 50;
        /** How long the breaker stays open before letting trial calls through. */
        private Duration waitDurationInOpenState = Duration.ofSeconds(10);
        /** Trial calls allowed while half open. */
        private int permittedCallsInHalfOpenState = 3;

        public int getSlidingWindowSize() { return slidingWindowSize; }
        public void setSlidingWindowSize(int slidingWindowSize) { this.slidingWindowSize = slidingWindowSize; }
        public int getMinimumNumberOfCalls() { return minimumNumberOfCalls; }
        public void setMinimumNumberOfCalls(int minimumNumberOfCalls) { this.minimumNumberOfCalls = minimumNumberOfCalls; }
        public float getFailureRateThreshold() { return failureRateThreshold; }
        public void setFailureRateThreshold(float failureRateThreshold) { this.failureRateThreshold = failureRateThreshold; }
        public Duration getWaitDurationInOpenState() { return waitDurationInOpenState; }
        public void setWaitDurationInOpenState(Duration waitDurationInOpenState) { this.waitDurationInOpenState = waitDurationInOpenState; }
        public int getPermittedCallsInHalfOpenState() { return permittedCallsInHalfOpenState; }
        public void setPermittedCallsInHalfOpenState(int permittedCallsInHalfOpenState) { this.permittedCallsInHalfOpenState = permittedCallsInHalfOpenState; }
    }
}
