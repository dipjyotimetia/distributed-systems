package com.banking.apigateway.filter;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Rejects request bodies above a per-path limit before they reach a service. A declared
 * Content-Length over the limit is answered with 413 and a problem body without reading the
 * body; a chunked body with no declared length is counted as it streams and fails with 413
 * once it passes the limit. Document uploads to the knowledge service get a higher limit.
 */
@Component
public class RequestSizeLimitFilter implements GlobalFilter, Ordered {

    static final String UPLOAD_PREFIX = "/api/v1/knowledge/";

    private final long defaultLimit;
    private final long uploadLimit;

    public RequestSizeLimitFilter(
            @Value("${gateway.request-limits.default-bytes:1048576}") long defaultLimit,
            @Value("${gateway.request-limits.upload-bytes:26214400}") long uploadLimit) {
        this.defaultLimit = defaultLimit;
        this.uploadLimit = uploadLimit;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        long limit = request.getPath().value().startsWith(UPLOAD_PREFIX) ? uploadLimit : defaultLimit;

        long declared = request.getHeaders().getContentLength();
        if (declared > limit) {
            return Problems.write(exchange.getResponse(), HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Request body exceeds the " + limit + " byte limit");
        }
        if (declared >= 0) {
            return chain.filter(exchange);
        }

        AtomicLong seen = new AtomicLong();
        ServerHttpRequest counted = new ServerHttpRequestDecorator(request) {
            @Override
            public Flux<DataBuffer> getBody() {
                return super.getBody().doOnNext(buffer -> {
                    if (seen.addAndGet(buffer.readableByteCount()) > limit) {
                        throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Request body too large");
                    }
                });
            }
        };
        return chain.filter(exchange.mutate().request(counted).build());
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
