package com.banking.apigateway.filter;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.instrumentation.reactor.v3_1.ContextPropagationOperator;
import java.net.URI;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * Makes the gateway a real hop in the distributed trace.
 *
 * <p>The OpenTelemetry Spring starter instruments the WebFlux server (the gateway's SERVER span)
 * but not the Reactor Netty client that Spring Cloud Gateway forwards with, so without this filter
 * the downstream request carries the caller's {@code traceparent} unchanged and every backend span
 * becomes a sibling of the gateway span instead of its child. This filter starts a CLIENT span for
 * the proxied call under the gateway's server span and writes that span's context into the
 * forwarded request headers (replacing any inbound {@code traceparent}/{@code tracestate}).
 */
@Component
public class TracePropagationFilter implements GlobalFilter, Ordered {

    /** Runs after route/URL resolution and header filters, just before the Netty routing filter. */
    public static final int ORDER = Ordered.LOWEST_PRECEDENCE - 1000;

    private static final List<String> TRACE_HEADERS = List.of("traceparent", "tracestate");

    private final Tracer tracer;
    private final TextMapPropagator propagator;

    @Autowired
    public TracePropagationFilter(ObjectProvider<OpenTelemetry> openTelemetry) {
        this(openTelemetry.getIfAvailable(GlobalOpenTelemetry::get));
    }

    TracePropagationFilter(OpenTelemetry openTelemetry) {
        this.tracer = openTelemetry.getTracer("com.banking.apigateway");
        this.propagator = openTelemetry.getPropagators().getTextMapPropagator();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return Mono.deferContextual(view -> {
            ServerHttpRequest request = exchange.getRequest();
            Context parent = parentContext(view, request);
            String method = request.getMethod().name();
            Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            URI target = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR);

            var builder = tracer.spanBuilder(route != null ? method + " " + route.getId() : method)
                    .setSpanKind(SpanKind.CLIENT)
                    .setParent(parent)
                    .setAttribute("http.request.method", method);
            if (route != null) {
                builder.setAttribute("gateway.route.id", route.getId());
            }
            if (target != null) {
                if (target.getHost() != null) {
                    builder.setAttribute("server.address", target.getHost());
                }
                if (target.getPort() > 0) {
                    builder.setAttribute("server.port", (long) target.getPort());
                }
                builder.setAttribute("url.path", target.getRawPath());
            }
            Span span = builder.startSpan();
            Context context = parent.with(span);

            ServerHttpRequest forwarded = request.mutate()
                    .headers(headers -> forwardTraceHeaders(headers, context))
                    .build();

            return chain.filter(exchange.mutate().request(forwarded).build())
                    .doOnSuccess(ignored -> recordStatus(span, exchange.getResponse().getStatusCode()))
                    .doOnError(error -> {
                        span.recordException(error);
                        span.setStatus(StatusCode.ERROR, error.getClass().getSimpleName());
                    })
                    .doFinally(signal -> span.end())
                    .contextWrite(ctx -> ContextPropagationOperator.storeOpenTelemetryContext(ctx, context));
        });
    }

    /**
     * Replaces the inbound trace headers with this hop's context. When the SDK is disabled
     * ({@code OTEL_SDK_DISABLED=true}) the propagator is a no-op and injects nothing, so the caller's
     * headers are kept: dropping them would start a new trace at the next service.
     */
    private void forwardTraceHeaders(HttpHeaders headers, Context context) {
        HttpHeaders inbound = new HttpHeaders();
        TRACE_HEADERS.forEach(name -> {
            List<String> values = headers.get(name);
            if (values != null) {
                inbound.put(name, List.copyOf(values));
            }
            headers.remove(name);
        });
        propagator.inject(context, headers, (carrier, key, value) -> carrier.set(key, value));
        if (headers.getFirst("traceparent") == null) {
            TRACE_HEADERS.forEach(name -> {
                List<String> values = inbound.get(name);
                if (values != null) {
                    headers.put(name, values);
                }
            });
        }
    }

    /**
     * The gateway's server span when the WebFlux instrumentation exposes it in the Reactor context;
     * otherwise the caller's {@code traceparent}. Without that fallback the client span would start a
     * new trace and drop the caller's trace id, splitting one request into two traces.
     */
    private Context parentContext(ContextView view, ServerHttpRequest request) {
        Context fromReactor = ContextPropagationOperator.getOpenTelemetryContextFromContextView(view, Context.current());
        if (Span.fromContext(fromReactor).getSpanContext().isValid()) {
            return fromReactor;
        }
        return propagator.extract(fromReactor, request.getHeaders(), HEADER_GETTER);
    }

    private static final TextMapGetter<HttpHeaders> HEADER_GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(HttpHeaders carrier) {
            return carrier.headerNames();
        }

        @Override
        public String get(HttpHeaders carrier, String key) {
            return carrier == null ? null : carrier.getFirst(key);
        }
    };

    private static void recordStatus(Span span, HttpStatusCode status) {
        if (status == null) {
            return;
        }
        span.setAttribute("http.response.status_code", (long) status.value());
        if (status.is5xxServerError()) {
            span.setStatus(StatusCode.ERROR);
        }
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
