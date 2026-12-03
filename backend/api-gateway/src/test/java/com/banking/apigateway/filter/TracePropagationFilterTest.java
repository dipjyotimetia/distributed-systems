package com.banking.apigateway.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.instrumentation.reactor.v3_1.ContextPropagationOperator;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

class TracePropagationFilterTest {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    private static final SpanContext SERVER_SPAN = SpanContext.create(
            "0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331", TraceFlags.getSampled(), TraceState.getDefault());

    @Test
    void forwardsAChildClientSpanInsteadOfTheCallersTraceparent() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/accounts")
                .header("traceparent", "00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01"));
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR,
                Route.async().id("accounts-service").uri("http://accounts-service:8080").predicate(e -> true).build());
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR,
                URI.create("http://accounts-service:8080/api/v1/accounts"));

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain chain = next -> {
            forwarded.set(next);
            next.getResponse().setStatusCode(HttpStatus.BAD_GATEWAY);
            return Mono.empty();
        };
        Context serverContext = Context.root().with(Span.wrap(SERVER_SPAN));

        new TracePropagationFilter(otel.getOpenTelemetry()).filter(exchange, chain)
                .contextWrite(ctx -> ContextPropagationOperator.storeOpenTelemetryContext(ctx, serverContext))
                .block();

        List<SpanData> spans = otel.getSpans();
        assertEquals(1, spans.size());
        SpanData client = spans.get(0);
        assertEquals(SpanKind.CLIENT, client.getKind());
        assertEquals("GET accounts-service", client.getName());
        assertEquals(SERVER_SPAN.getTraceId(), client.getTraceId());
        assertEquals(SERVER_SPAN.getSpanId(), client.getParentSpanId());
        assertEquals(StatusCode.ERROR, client.getStatus().getStatusCode());
        assertEquals("accounts-service", client.getAttributes().get(
                io.opentelemetry.api.common.AttributeKey.stringKey("server.address")));

        String traceparent = forwarded.get().getRequest().getHeaders().getFirst("traceparent");
        assertEquals("00-" + client.getTraceId() + "-" + client.getSpanId() + "-01", traceparent);
        assertNotEquals("00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01", traceparent);
        assertNull(forwarded.get().getRequest().getHeaders().getFirst("tracestate"));
    }
    @Test
    void continuesTheCallersTraceWhenNoServerSpanIsInTheReactorContext() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/payments")
                .header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"));
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR,
                Route.async().id("payments-service").uri("http://payments-service:8080").predicate(e -> true).build());

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain chain = next -> {
            forwarded.set(next);
            return Mono.empty();
        };

        new TracePropagationFilter(otel.getOpenTelemetry()).filter(exchange, chain).block();

        SpanData client = otel.getSpans().get(0);
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", client.getTraceId());
        assertEquals("00f067aa0ba902b7", client.getParentSpanId());
        assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-" + client.getSpanId() + "-01",
                forwarded.get().getRequest().getHeaders().getFirst("traceparent"));
    }

    @Test
    void keepsTheCallersTraceparentWhenTheSdkIsDisabled() {
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/payments")
                .header("traceparent", traceparent)
                .header("tracestate", "vendor=1"));

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain chain = next -> {
            forwarded.set(next);
            return Mono.empty();
        };

        new TracePropagationFilter(OpenTelemetry.noop()).filter(exchange, chain).block();

        assertEquals(traceparent, forwarded.get().getRequest().getHeaders().getFirst("traceparent"));
        assertEquals("vendor=1", forwarded.get().getRequest().getHeaders().getFirst("tracestate"));
    }
}
