# Observability & Monitoring

This document covers the observability stack for the Banking Microservices Application, including distributed tracing, metrics, and logging.

## Overview

The application implements the three pillars of observability:
- **Traces**: OpenTelemetry with Jaeger
- **Metrics**: Micrometer and Go/Python `/metrics` scraped by Prometheus, plus RED and
  service-graph metrics derived from spans in the OTel Collector
- **Logs**: Loki. Services that export OTLP logs (Java services, user-service) go through the
  collector; every other container's stdout is shipped by Grafana Alloy. Each line carries
  `trace_id`/`span_id`, so a log line links to its trace.

All three are shown together in the **Banking — Service Observability** Grafana dashboard
(see [Grafana Dashboards](#grafana-dashboards)).

## Architecture

### Trace export (OpenTelemetry)

Services emit OTLP traces. **Docker Compose** and **Kubernetes** both send OTLP through the OpenTelemetry Collector (same actuator / Spring Security span filters) before Jaeger.

```mermaid
flowchart LR
  subgraph clients["Application services"]
    frontend[frontend]
    gateway[api-gateway]
    accounts[accounts-service]
    transactions[transactions-service]
    users[user-service]
    fraud[fraud-service]
    kyc[kyc-service]
    cards[cards-service]
    disputes[disputes-service]
    notif[notification-service]
    ai[ai-service]
  end
  collector[otel-collector]
  jaeger[jaeger]

  frontend --> collector
  gateway --> collector
  accounts --> collector
  transactions --> collector
  users --> collector
  fraud --> collector
  kyc --> collector
  cards --> collector
  disputes --> collector
  notif --> collector
  ai --> collector
  collector --> jaeger
```

Compose and Kubernetes route every instrumented service through the collector;
the Java/.NET path above is not a special case.

### OpenTelemetry trace data processing

How trace data moves from code to storage:

1. **SDK** — Auto-instrumentation and manual spans run in-process; `tracecontext` propagates IDs across HTTP calls; the sampler decides whether to record; spans are batched (for example `BatchSpanProcessor` with queue and export intervals in Spring config) and exported over **OTLP** (gRPC on `:4317` for Java services, HTTP/protobuf on `:4318` for the frontend where configured).
2. **Collector** — Compose uses [`config/otel-collector.yaml`](config/otel-collector.yaml); Kubernetes uses [`kubernetes/observability/otel-collector.yaml`](kubernetes/observability/otel-collector.yaml). The two configs have the same pipelines:
   - **traces**: `otlp → filter → PII scrubbing → batch`, exported to Jaeger and to the `spanmetrics` and `servicegraph` connectors.
   - **metrics**: OTLP SDK metrics plus the connector output, exposed for Prometheus on `:8889` (scrape job `otel-collector`). The series are `traces_span_metrics_calls_total`, `traces_span_metrics_duration_seconds_*`, `traces_service_graph_request_total`, `traces_service_graph_request_failed_total` and `traces_service_graph_request_server_seconds_*`. They keep `job="otel-collector"`, so filter by `service_name`.
   - **logs**: `otlp → PII scrubbing → batch`, exported to Loki's OTLP endpoint (`/otlp`).
3. **Jaeger** — receives filtered OTLP from the collector (`jaeger:4317` on the Compose/K8s network). Host OTLP ports `:4317` / `:4318` are published on the collector in Compose.

```mermaid
flowchart TB
  subgraph sdk["OpenTelemetry SDK (each service)"]
    instr[Instrumentation]
    prop[Context propagation tracecontext]
    samp[Sampler e.g. always_on]
    batch[Batch span processor]
    export[OTLP exporter]
    instr --> prop --> samp --> batch --> export
  end

  export --> recv[Collector receiver otlp]
  recv --> filt[Processor filter]
  filt --> out[Exporter otlp to Jaeger]
  out --> store[(Trace storage)]
  store --> ui[Jaeger UI]
```

### Metrics and logs (summary)

```mermaid
flowchart LR
  subgraph svc["Services"]
    M[Micrometer / Go and Python /metrics]
    O[OTLP spans and logs]
    L[JSON / text stdout]
  end
  col[otel-collector<br/>spanmetrics + servicegraph]
  alloy[grafana alloy]
  prom[prometheus]
  loki[loki]
  jaeger[jaeger]
  graf[grafana]

  M --> prom
  O --> col
  col -- traces --> jaeger
  col -- ":8889 metrics" --> prom
  col -- logs --> loki
  L --> alloy --> loki
  prom --> graf
  loki --> graf
```

Alloy ([`config/alloy/config.alloy`](config/alloy/config.alloy) in Compose,
[`kubernetes/observability/promtail.yaml`](kubernetes/observability/promtail.yaml) in K8s; despite
the legacy file and ConfigMap name, that DaemonSet runs `grafana/alloy`, not the end-of-life Promtail) reads
`trace_id`/`span_id` from JSON lines and from the Java `[trace_id=… span_id=…]` pattern, and stores
them as Loki structured metadata. It also sets a `level` label. Compose containers labelled
`banking.logs: otlp` already export OTLP logs, so Alloy skips their stdout and those logs are not
stored twice.

## Quick Start

### Starting the Observability Stack
```bash
# Start monitoring services (collector filters traces, then exports to Jaeger)
docker compose up -d prometheus grafana jaeger loki alloy otel-collector

# Verify services are running
curl http://localhost:9090/api/v1/targets  # Prometheus targets
curl http://localhost:16686/api/v3/services   # Jaeger services
curl http://localhost:13133                # Collector health
curl http://localhost:3100/ready           # Loki
curl -s 'http://localhost:9090/api/v1/query?query=sum(traces_span_metrics_calls_total)'  # span metrics
curl http://localhost:3001                 # Grafana
```

### Access Points
- **Jaeger UI**: http://localhost:16686 - Distributed tracing
- **Prometheus**: http://localhost:9090 - Metrics and targets
- **Grafana**: http://localhost:3001 - Dashboards and visualization
- **OTLP (Compose collector)**: localhost:4317 (gRPC) and localhost:4318 (HTTP)
- **Collector health**: http://localhost:13133
- **Loki**: http://localhost:3100 (query it through Grafana → Explore → Loki)
- **Alloy UI**: http://localhost:12345 (log pipeline status)

## Distributed Tracing

### OpenTelemetry Configuration

| Environment | Java services | Next.js frontend |
|---|---|---|
| Compose | `http://otel-collector:4317` (gRPC) | `http://otel-collector:4318/v1/traces` (HTTP/protobuf) |
| Kubernetes | `http://otel-collector.observability:4317` (gRPC) | `http://otel-collector.observability:4318/v1/traces` (HTTP/protobuf) |

For other services, use the settings in the deployment configuration.
The [collector](kubernetes/observability/otel-collector.yaml) defines
separate trace, metrics, and log pipelines, including OTLP export to Loki
for logs. See [trace filtering](docs/TRACE_FILTERING.md) for the filter rules.

### Trace Propagation

HTTP, gRPC, and Kafka headers propagate W3C trace context (`traceparent` / `tracestate`).

End-to-end path: **browser** (`frontend-browser` via `/api/otel`) → **Next.js** proxies
(`withTraceparent` / `tracedFetch`) → **api-gateway** → backend services → DB / gRPC /
Kafka / Temporal.

| Surface | Notes |
|---|---|
| Frontend browser | Web SDK with fetch and XMLHttpRequest instrumentation; OTLP via same-origin `/api/otel` |
| Frontend Node | `BatchSpanProcessor`, W3C propagator; all `/api/v1/*` proxies inject context |
| api-gateway | The starter instruments the WebFlux server but not the Reactor Netty client. `TracePropagationFilter` starts a CLIENT span per proxied call and forwards *its* `traceparent`, so backend spans are children of the gateway rather than siblings. |
| Java services | OTel Spring starter. Ledger and transactions-query gRPC servers, and the transactions → ledger / fraud and payments → ledger / fraud clients, use `GrpcTelemetry` interceptors. The Kafka outbox stores `trace_parent`, and the relay publishes under a PRODUCER span parented to it. |
| Go services | `otelgrpc` / `otelhttp` (including outbound vendor, provider and schema-registry HTTP clients); W3C tracecontext + baggage propagator. notification extracts Kafka `traceparent`. |
| Go outboxes | `kyc.outbox` and `disputes.workflow_outbox` store the request's `trace_parent`. The dispatcher starts the Temporal workflow under a PRODUCER span in that trace. |
| Python ai-service | OTLP tracer provider, httpx / urllib3 / gRPC client instrumentation, Temporal `TracingInterceptor` on client and worker |
| .NET user-service | ASP.NET Core, HttpClient and Npgsql tracing; OTLP traces and logs |
| Temporal | Go: SDK contrib interceptor on the client (the worker inherits it). Python: `temporalio.contrib.opentelemetry`. Java workers: OpenTracing shim over OTel. |
| Simulation client | OTLP HTTP; one span per journey, and a CLIENT span per request with header injection. Its own `/metrics` on `:3001` counts journeys by outcome and requests by operation and status |

Verify connected traces with `tests/integration/verify-banking-trace.py` against Jaeger.

### Custom Instrumentation

**Backend Services (Java)**:
```java
@Autowired
private Tracer tracer;

// Create custom span
Span span = tracer.spanBuilder("custom-operation")
    .setAttribute("user.id", userId)
    .startSpan();
try (Scope scope = span.makeCurrent()) {
    // Your business logic here
    span.setStatus(StatusCode.OK);
} catch (Exception e) {
    span.recordException(e);
    span.setStatus(StatusCode.ERROR, e.getMessage());
} finally {
    span.end();
}
```

**Frontend (TypeScript)**:
```typescript
import { trace } from '@opentelemetry/api';

const tracer = trace.getTracer('frontend');

// Create span for API call
const span = tracer.startSpan('api-call', {
  attributes: {
    'http.method': 'POST',
    'http.url': '/api/v1/users/register'
  }
});

try {
  const response = await fetch('/api/v1/users/register', options);
  span.setAttributes({
    'http.status_code': response.status
  });
} finally {
  span.end();
}
```

### Viewing Traces

1. **Open Jaeger UI**: http://localhost:16686
2. **Select Service**: Choose from dropdown (user-service, accounts-service, etc.)
3. **Find Traces**: Use filters like operation name, duration, or tags
4. **Analyze Spans**: Click on traces to see detailed span information

### Common Trace Patterns

**Successful User Registration Flow**:
```
frontend → api-gateway → user-service → postgres
                      ↓
                  accounts-service → postgres
```

**Error Scenarios**:
- Database connection failures
- Service timeout errors
- Validation errors with stack traces

## Metrics

### Micrometer Integration

All backend services expose metrics via Spring Boot Actuator:

```bash
# View available metrics
curl http://localhost:8081/actuator/metrics

# View specific metric
curl http://localhost:8081/actuator/metrics/http.server.requests
curl http://localhost:8081/actuator/metrics/jvm.memory.used
```

### Prometheus Configuration

**Prometheus scrapes metrics from** (Compose: [`config/prometheus.yml`](config/prometheus.yml);
Kubernetes: [`kubernetes/observability/prometheus-config.yaml`](kubernetes/observability/prometheus-config.yaml)):
- user-service, accounts-service, transactions-service, api-gateway: `:8080/actuator/prometheus`
  (the gateway includes `resilience4j_circuitbreaker_*` per-route breaker state). user-service is
  .NET with prometheus-net: its HTTP series are `http_requests_received_total{controller,action,code}`;
  it has no `users_*` business counters, so registrations and logins are counted from
  `action="Register"` / `action="Login"` by status code.
- Go services on their metrics port: fraud `:9091`, kyc `:9092`, cards `:9093`, openbanking `:9097`;
  notification `:8080/metrics`. disputes-service exposes no `/metrics` endpoint yet (its telemetry
  goes over OTLP), so it has no scrape job.
- ai-service and knowledge-service: `:8080/metrics`.
- `otel-collector:8889`: OTLP SDK metrics plus span metrics. Business histograms keep their OTel
  unit as a suffix, e.g. `transactions.deposit.amount` (unit `usd`) becomes
  `transactions_deposit_amount_usd_bucket` under `job="otel-collector"`. The values are in the
  account's currency, whatever the unit string says.
- Compose only: `postgres-exporter:9187` (job `postgres`, `pg_*` series). Postgres itself does not
  serve Prometheus metrics.

The collector runs a `memory_limiter` processor first in every pipeline (80% of the container
memory limit, 20% spike headroom), so a burst gets back-pressure instead of an OOM kill.

**Key Metrics**:
- `http_server_requests_total` - HTTP request counts
- `http_server_requests_duration_seconds` - Request latency
- `jvm_memory_used_bytes` - Memory usage
- `database_connections_active` - Database connection pool
- `custom_business_metrics_total` - Custom business metrics

### Custom Metrics

**Counter Example**:
```java
@Component
public class UserMetrics {
    private final Counter userRegistrations;
    
    public UserMetrics(MeterRegistry meterRegistry) {
        this.userRegistrations = Counter.builder("user.registrations")
            .description("Number of user registrations")
            .tag("service", "user-service")
            .register(meterRegistry);
    }
    
    public void incrementRegistrations() {
        userRegistrations.increment();
    }
}
```

**Timer Example**:
```java
@Timed(value = "user.registration.duration", description = "User registration duration")
public User registerUser(UserRegistrationRequest request) {
    // Implementation
}
```

### PromQL Queries

**Common Queries**:
```promql
# Request rate per service
rate(http_server_requests_total[5m])

# 95th percentile response time
histogram_quantile(0.95, rate(http_server_requests_duration_seconds_bucket[5m]))

# Error rate
rate(http_server_requests_total{status=~"5.."}[5m])

# Memory usage by service
jvm_memory_used_bytes{area="heap"}

# Database connections
hikaricp_connections_active{pool="banking_app"}
```

## Grafana Dashboards

### Banking — Service Observability

[`config/grafana/provisioning/dashboards/banking-observability.json`](config/grafana/provisioning/dashboards/banking-observability.json)
is provisioned in Compose. An identical copy in `kubernetes/observability/dashboards/` is loaded in
Kubernetes. It is built from span metrics, so every instrumented service appears whatever its
language. Rows:

| Row | Source | What it shows |
|---|---|---|
| Golden signals | spanmetrics, Loki | request rate, error ratio and p95 of SERVER/CONSUMER spans; services reporting; log and error-log rate |
| RED per service | spanmetrics | rate / error ratio / p95 per `service_name` |
| Service dependencies | servicegraph | caller → callee edges with rate, failure %, p95 |
| Operations | spanmetrics | busiest and slowest span names |
| Logs | Loki | volume by service and level; errors/warnings; all logs filtered by the *Log search* regex |
| Traces | Loki, Jaeger UI | trace ids that logged errors (click to open in Jaeger) and Jaeger search links for *Trace service* |

Correlations, provisioned in the Grafana datasources:
- **Loki → Jaeger**: expand a log line; the `TraceID` field opens the trace.
- **Prometheus exemplar → Jaeger**: span-metric exemplars carry `trace_id`.
- **Trace → logs**: paste the trace id into *Log search* to see every line of that request.

> **Jaeger v2 and Grafana.** `jaegertracing/jaeger:2.x` serves only its `/api/v3` query API.
> Grafana's bundled Jaeger plugin calls the removed `/api/services` and `/api/traces` routes and
> gets 404, so querying the *Jaeger* datasource from Grafana (Explore, trace panels) does not work.
> Trace links therefore open the Jaeger UI at `http://localhost:16686`. In Kubernetes, run
> `kubectl -n observability port-forward svc/jaeger 16686:16686` first.

Other dashboards: `banking-slos.json` (SLOs) and, in Kubernetes, the `banking-app-*` health,
architecture, errors, performance and infrastructure dashboards.

### Creating Custom Dashboards

1. **Access Grafana**: http://localhost:3001
2. **Add Data Source**: Prometheus (http://prometheus:9090)
3. **Import Dashboard**: Use dashboard ID or JSON
4. **Create Panel**: Add PromQL queries and visualizations

### Dashboard Variables

```
# Service variable
label_values(http_server_requests_total, service)

# Instance variable  
label_values(http_server_requests_total{service="$service"}, instance)
```

### Alert Rules

**High Error Rate Alert**:
```yaml
groups:
  - name: banking_app
    rules:
      - alert: HighErrorRate
        expr: rate(http_server_requests_total{status=~"5.."}[5m]) > 0.1
        for: 2m
        labels:
          severity: warning
        annotations:
          summary: "High error rate detected"
          description: "Service {{ $labels.service }} has error rate above 10%"
```

## Logging

### Structured Logging

Every log line carries the active span's `trace_id` and `span_id`:

| Runtime | Format |
|---|---|
| Go (fraud, kyc, cards, disputes, notification, openbanking) | `slog` JSON to stdout via `otelsetup.InitLogging` / `telemetry.InitLogging`. `LOG_LEVEL` sets the level, and the stdlib `log` package is routed through the same handler. |
| Python (ai-service, knowledge-service) | One JSON object per line (`telemetry.configure_logging`, `log_format.py`), uvicorn included |
| Java | logback pattern `[trace_id=… span_id=…]` on stdout, plus OTLP logs via the starter |
| .NET user-service | JSON console with TraceId/SpanId, plus OTLP logs (`OTEL_LOGS_EXPORTER=none` turns them off) |
| Next.js | `lib/logger.ts` JSON entries include `trace_id`/`span_id` |

Example:

```json
{
  "timestamp": "2025-01-20T10:30:00.123Z",
  "level": "INFO",
  "thread": "http-nio-8081-exec-1",
  "logger": "com.banking.userservice.controller.UserController",
  "message": "User registration successful",
  "trace_id": "80f198ee56343ba864fe8b2a57d3eff7",
  "span_id": "e457b5a2e4d86bd1",
  "user_id": "12345",
  "username": "john_doe"
}
```

### Log Levels

**Configuration in application.yml**:
```yaml
logging:
  level:
    com.banking: INFO
    org.springframework.web: DEBUG
    org.hibernate.SQL: DEBUG
```

**Runtime Configuration**:
```bash
# Change log level without restart
curl -X POST "http://localhost:8081/actuator/loggers/com.banking.userservice" \
  -H "Content-Type: application/json" \
  -d '{"configuredLevel": "DEBUG"}'
```

### Centralized Logging

Logs are stored in Loki. In Grafana use Explore → Loki, or the dashboard's Logs row:

```logql
{service_name="kyc-service"} | detected_level="error"
{service_name=~".+"} | trace_id="4bf92f3577b34da6a3ce929d0e0e4736"
```

**Raw container output**:
```bash
# All services
docker compose logs -f

# Specific services
docker compose logs -f user-service accounts-service

# Filter by log level
docker compose logs | grep '"level":"ERROR"'

# Search for specific user
docker compose logs | grep '"user_id":"12345"'
```

### Log Correlation

Logs are automatically correlated with traces using:
- `trace_id`: Links log entries to distributed traces
- `span_id`: Links to specific span within trace
- `user_id`: Business context correlation

## Performance Monitoring

### SLA/SLI Definitions

**Service Level Indicators**:
- Availability: 99.9% uptime
- Latency: 95% of requests < 500ms
- Error Rate: < 1% error rate
- Throughput: Support 1000 req/min per service

**Monitoring Queries**:
```promql
# Availability
up{job=~".*-service"}

# Latency SLI
histogram_quantile(0.95, 
  rate(http_server_requests_duration_seconds_bucket[5m])
) < 0.5

# Error Rate SLI  
(
  rate(http_server_requests_total{status=~"5.."}[5m]) / 
  rate(http_server_requests_total[5m])
) < 0.01
```

### Resource Monitoring

**JVM Metrics**:
- Heap memory usage and GC activity
- Thread pool utilization
- CPU usage per service

**Database Metrics**:
- Connection pool usage
- Query execution time
- Lock wait time
- Active connections

**Infrastructure Metrics**:
- Container CPU/Memory usage
- Network I/O
- Disk space utilization

## Debugging with Observability

### Trace-Driven Debugging

1. **Identify Slow Requests**: Use Jaeger to find high-latency traces
2. **Analyze Span Details**: Look at span attributes and events
3. **Find Root Cause**: Identify bottleneck spans in the trace
4. **Correlate with Logs**: Use trace_id to find related log entries

### Error Investigation

1. **Error Detection**: Prometheus alerts or Grafana dashboards
2. **Trace Analysis**: Find failing requests in Jaeger
3. **Log Correlation**: Search logs using trace_id
4. **Root Cause**: Analyze exception stack traces and context

### Performance Analysis

```promql
# Top slowest endpoints
topk(5, 
  histogram_quantile(0.95, 
    rate(http_server_requests_duration_seconds_bucket[5m])
  )
)

# Database query performance
histogram_quantile(0.95, 
  rate(database_query_duration_seconds_bucket[5m])
) by (query_type)
```

## Best Practices

### Instrumentation

1. **Meaningful Span Names**: Use descriptive operation names
2. **Rich Attributes**: Add business context to spans
3. **Error Handling**: Always record exceptions in spans
4. **Sampling**: Use appropriate sampling rates for production

### Metrics

1. **Cardinality Control**: Avoid high-cardinality tags
2. **Business Metrics**: Track KPIs relevant to business
3. **SLI Metrics**: Focus on user-facing indicators
4. **Resource Metrics**: Monitor system health

### Logging

1. **Structured Format**: Use JSON for machine readability
2. **Context Propagation**: Include trace IDs in all logs
3. **Log Levels**: Use appropriate levels (DEBUG, INFO, WARN, ERROR)
4. **Sensitive Data**: Never log passwords or PII

## Troubleshooting Observability

### No Traces in Jaeger

1. **Check Service Configuration**:
   ```bash
   docker compose exec user-service env | grep OTEL
   ```

2. **Verify OTLP Collector**:
   ```bash
   curl -fsS http://localhost:16686/api/v3/services
   docker compose logs otel-collector
   ```

3. **Enable Debug Logging**:
   ```bash
   export OTEL_LOG_LEVEL=DEBUG
   docker compose restart user-service
   ```

### Missing Metrics in Prometheus

1. **Check Actuator Endpoints**:
   ```bash
   curl http://localhost:8081/actuator/health
   curl http://localhost:8081/actuator/prometheus
   ```

2. **Verify Prometheus Targets**:
   ```bash
   curl http://localhost:9090/api/v1/targets
   ```

3. **Check Service Discovery**:
   ```bash
   docker compose logs prometheus
   ```

### Grafana Dashboard Issues

1. **Data Source Configuration**: Ensure Prometheus URL is correct
2. **Query Validation**: Test PromQL queries in Prometheus UI
3. **Time Range**: Verify dashboard time range settings
4. **Variable Values**: Check dashboard variable configurations

## Known tracing gaps

These were found in the telemetry review and are not yet fixed:

- **notification-service**: the delivery worker runs detached from the Kafka consume span, so
  provider calls start a new trace.
- **Go services** do not flush spans on SIGTERM (no graceful `TracerProvider.Shutdown` on signal).
- **No DB spans** in the Go services or knowledge-service (Java uses JDBC instrumentation; .NET uses Npgsql).
- **Java Temporal clients** (statement exports, payments) have no client tracing interceptor. A
  statement export's workflow is not parented to the HTTP request that started it.
- **`java.net.http.HttpClient`** calls are not instrumented by the Spring starter.
- **payments-service** sets `OTEL_LOGS_EXPORTER=none`, so its logs reach Loki only through stdout.
- **LiteLLM** calls from ai-service go over aiohttp, which is not instrumented.
- **Grafana ↔ Jaeger v2**: see the note under [Grafana Dashboards](#grafana-dashboards).

## Production Considerations

### Sampling

Configure appropriate sampling rates:
```yaml
# 10% sampling for high-throughput services
OTEL_TRACES_SAMPLER: "traceidratio"
OTEL_TRACES_SAMPLER_ARG: "0.1"
```

### Retention

Configure data retention policies:
- **Jaeger**: 7 days for traces
- **Prometheus**: 15 days for metrics  
- **Logs**: 30 days with rotation

### Security

- Enable authentication for Grafana
- Secure Prometheus and Jaeger endpoints
- Use TLS for OTLP communication
- Sanitize sensitive data in traces/logs
## Hybrid payment operations

The Compose payments overlay and the Kubernetes observability stack expose
payment signals under the `hybrid-payments` scrape job. Artemis queue counts can be inspected through the broker management interface.

| Signal | Prometheus series |
| --- | --- |
| Age of the oldest nonterminal payment | `payments_oldest_pending_seconds` |
| Age of the oldest unpublished outbox record | `payments_outbox_oldest_seconds{destination="workflow|mq|kafka"}`, with one series per destination |
| Age of the oldest unpublished transaction event | `transactions_outbox_oldest_seconds` (ready rows only; excludes quarantined `failed_at`) on the Banking App dashboard |
| Quarantined transaction outbox rows | `transactions_outbox_quarantined_total` when encode/publish exhausts `TRANSACTIONS_OUTBOX_MAX_ATTEMPTS` |
| Reconciliation discrepancies retained for review | `payments_reconciliation_discrepancies` |

Use the backout queue depth to see messages awaiting operator inspection.
A nonzero outbox age during an outage identifies the destination still
awaiting acknowledgement. A rising quarantine counter means poison or
permanently failing payloads are being skipped so later events can publish;
inspect `transactions_service.event_outbox` rows with `failed_at` set (they are
deleted after the same retention window as published rows).

The payments API saves the W3C trace context alongside the payment.
Temporal activities, MQ publications, clearing replies, and Kafka
publications carry forward that context. Search Jaeger for the
`payment.id` span attribute. The payment spans carry the payment UUID
and operation name. The fixed-width clearing records carry correlation
and clearing references.
