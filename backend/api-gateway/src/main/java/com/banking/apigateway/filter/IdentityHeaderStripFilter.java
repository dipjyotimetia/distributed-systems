package com.banking.apigateway.filter;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Removes client-supplied identity headers ({@link AuthenticationFilter#IDENTITY_HEADERS}) from
 * every routed request, including the public and health routes that do not run
 * {@link AuthenticationFilter}. Only that filter, after validating a JWT, may set them.
 */
@Component
public class IdentityHeaderStripFilter implements GlobalFilter, Ordered {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return chain.filter(AuthenticationFilter.withoutIdentityHeaders(exchange));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
