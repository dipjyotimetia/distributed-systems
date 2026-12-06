package com.banking.apigateway.filter;

import com.banking.apigateway.config.RouterValidator;
import com.banking.apigateway.util.JwtUtil;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.impl.DefaultClaims;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthenticationFilterTest {

    @Mock
    private JwtUtil jwtUtil;

    @Spy
    private RouterValidator routerValidator = new RouterValidator();

    @Mock
    private GatewayFilterChain chain;

    @InjectMocks
    private AuthenticationFilter filter;

    @Test
    void forwardsValidatedUserIdOverClientSuppliedHeader() {
        Claims claims = new DefaultClaims(Map.of("userId", 42));
        when(jwtUtil.isInvalid("tok")).thenReturn(false);
        when(jwtUtil.getAllClaimsFromToken("tok")).thenReturn(claims);
        when(chain.filter(any())).thenReturn(Mono.empty());

        ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/accounts")
                        .header("Authorization", "Bearer tok")
                        .header("X-User-Id", "spoofed")
                        .build());

        filter.filter(exchange, chain).block();

        ArgumentCaptor<ServerWebExchange> forwarded = ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(forwarded.capture());
        assertEquals("42", forwarded.getValue().getRequest().getHeaders().getFirst("X-User-Id"));
    }

    @Test
    void rejectsValidTokensWithoutAUserIdClaim() {
        when(jwtUtil.isInvalid("tok")).thenReturn(false);
        when(jwtUtil.getAllClaimsFromToken("tok")).thenReturn(new DefaultClaims(Map.of("sub", "alice")));

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/accounts").header("Authorization", "Bearer tok").build());

        filter.filter(exchange, chain).block();

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        verify(chain, never()).filter(any());
    }

    @Test
    void stripsClientSuppliedIdentityHeadersOnPublicRoutes() {
        when(chain.filter(any())).thenReturn(Mono.empty());

        ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/users/login")
                        .header("X-User-Id", "spoofed")
                        .header("X-User-Roles", "ADMIN")
                        .build());

        filter.filter(exchange, chain).block();

        ArgumentCaptor<ServerWebExchange> forwarded = ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(forwarded.capture());
        var headers = forwarded.getValue().getRequest().getHeaders();
        assertNull(headers.getFirst("X-User-Id"));
        assertNull(headers.getFirst("X-User-Roles"));
    }

    @Test
    void theGlobalFilterStripsIdentityHeadersOnEveryRoute() {
        when(chain.filter(any())).thenReturn(Mono.empty());
        ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/user-service/health").header("X-User-Id", "spoofed").build());

        new IdentityHeaderStripFilter().filter(exchange, chain).block();

        ArgumentCaptor<ServerWebExchange> forwarded = ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(forwarded.capture());
        assertNull(forwarded.getValue().getRequest().getHeaders().getFirst("X-User-Id"));
    }
}
