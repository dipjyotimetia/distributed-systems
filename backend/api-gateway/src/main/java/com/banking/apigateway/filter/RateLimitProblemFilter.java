package com.banking.apigateway.filter;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * The stock RequestRateLimiter filter rejects with a bare 429 and no body. This filter lets
 * it run unchanged and fills in the empty rejection with a problem+json body and a
 * Retry-After header, consistent with the other gateway errors. Responses that already have
 * a body (a 429 proxied from a service) are not touched, because those are written with
 * writeWith, not setComplete.
 */
@Component
public class RateLimitProblemFilter implements GlobalFilter, Ordered {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpResponse decorated = new ServerHttpResponseDecorator(exchange.getResponse()) {
            @Override
            public Mono<Void> setComplete() {
                if (!isCommitted() && getStatusCode() != null
                        && getStatusCode().value() == HttpStatus.TOO_MANY_REQUESTS.value()) {
                    getHeaders().set("Retry-After", String.valueOf(retryAfterSeconds()));
                    return Problems.write(getDelegate(), HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                            "Too many requests, retry shortly");
                }
                return super.setComplete();
            }

            // One request costs requestedTokens and the bucket refills replenishRate per second.
            private long retryAfterSeconds() {
                try {
                    long rate = Long.parseLong(getHeaders().getFirst("X-RateLimit-Replenish-Rate"));
                    long cost = Long.parseLong(getHeaders().getFirst("X-RateLimit-Requested-Tokens"));
                    return Math.max(1, (cost + rate - 1) / Math.max(1, rate));
                } catch (RuntimeException e) {
                    return 1;
                }
            }
        };
        return chain.filter(exchange.mutate().response(decorated).build());
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}
