package com.banking.apigateway.filter;

import com.banking.apigateway.config.RouterValidator;
import com.banking.apigateway.util.JwtUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.List;

@RefreshScope
@Component
public class AuthenticationFilter implements GatewayFilter {

    @Autowired
    private RouterValidator routerValidator;

    @Autowired
    private JwtUtil jwtUtil;

    /**
     * Identity headers only this filter may set. They are removed from every incoming request,
     * public routes included, so a client can never hand a downstream service an identity.
     */
    static final List<String> IDENTITY_HEADERS = List.of("X-User-Id", "X-User-Roles", "X-Username");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerWebExchange stripped = withoutIdentityHeaders(exchange);
        ServerHttpRequest request = stripped.getRequest();

        // Check if the request requires authentication
        if (routerValidator.requiresAuthentication.test(request)) {
            String authorization = request.getHeaders().getFirst("Authorization");
            if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                    || authorization.length() <= 7) {
                return unauthorized(stripped);
            }

            String token = authorization.substring(7);
            if (jwtUtil.isInvalid(token)) {
                return unauthorized(stripped);
            }

            Object userId;
            try {
                userId = jwtUtil.getAllClaimsFromToken(token).get("userId");
            } catch (RuntimeException e) {
                return unauthorized(stripped);
            }
            if (userId == null || String.valueOf(userId).isBlank()) {
                return unauthorized(stripped);
            }
            return chain.filter(withUserIdHeader(stripped, String.valueOf(userId)));
        }
        return chain.filter(stripped);
    }

    static ServerWebExchange withoutIdentityHeaders(ServerWebExchange exchange) {
        var headers = exchange.getRequest().getHeaders();
        if (IDENTITY_HEADERS.stream().noneMatch(headers::containsHeader)) {
            return exchange;
        }
        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(h -> IDENTITY_HEADERS.forEach(h::remove))
                .build();
        return exchange.mutate().request(request).build();
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        String path = exchange.getRequest().getPath().value();
        if (path.equals("/api/v1/movements") || path.startsWith("/api/v1/movements/")) {
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            byte[] error = "{\"code\":\"UNAUTHENTICATED\"}".getBytes(StandardCharsets.UTF_8);
            return response.writeWith(Mono.just(response.bufferFactory().wrap(error)));
        }
        return response.setComplete();
    }

    // Forward the validated user id so the per-user rate limiter has a key. Any
    // client-supplied value was already stripped; downstream services still re-validate the JWT.
    private static ServerWebExchange withUserIdHeader(ServerWebExchange exchange, String userId) {
        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(h -> h.set("X-User-Id", userId))
                .build();
        return exchange.mutate().request(request).build();
    }
}
