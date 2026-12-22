// Package telemetry holds the simulator's logs, traces and counters.
package telemetry

import (
	"bytes"
	"cmp"
	"context"
	"fmt"
	"io"
	"log/slog"
	"maps"
	"os"
	"slices"
	"strings"
	"sync"
	"time"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracehttp"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/sdk/resource"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	semconv "go.opentelemetry.io/otel/semconv/v1.37.0"
	"go.opentelemetry.io/otel/trace"
)

const service = "simulation-client"

// Init installs JSON logs that carry trace ids, and OTLP over HTTP when an endpoint is set.
func Init(ctx context.Context) (func(context.Context) error, error) {
	level := slog.LevelInfo
	_ = level.UnmarshalText([]byte(strings.TrimSpace(os.Getenv("LOG_LEVEL")))) // an unknown level keeps info
	handler := traceHandler{slog.NewJSONHandler(os.Stderr, &slog.HandlerOptions{Level: level})}
	slog.SetDefault(slog.New(handler).With("service", service))
	otel.SetTextMapPropagator(propagation.NewCompositeTextMapPropagator(propagation.TraceContext{}, propagation.Baggage{}))
	if os.Getenv("OTEL_SDK_DISABLED") == "true" || os.Getenv("OTEL_EXPORTER_OTLP_ENDPOINT") == "" {
		return func(context.Context) error { return nil }, nil
	}
	exporter, err := otlptracehttp.New(ctx)
	if err != nil {
		return nil, err
	}
	name := cmp.Or(os.Getenv("OTEL_SERVICE_NAME"), service)
	// resource.Default already carries OTEL_RESOURCE_ATTRIBUTES.
	res, err := resource.Merge(resource.Default(), resource.NewSchemaless(semconv.ServiceName(name)))
	if err != nil {
		return nil, err
	}
	provider := sdktrace.NewTracerProvider(sdktrace.WithBatcher(exporter), sdktrace.WithResource(res))
	otel.SetTracerProvider(provider)
	return provider.Shutdown, nil
}

// Tracer starts the span that groups a session's or a journey's requests.
func Tracer() trace.Tracer { return otel.Tracer(service) }

type traceHandler struct{ slog.Handler }

func (h traceHandler) Handle(ctx context.Context, record slog.Record) error {
	if sc := trace.SpanContextFromContext(ctx); sc.IsValid() {
		record.AddAttrs(slog.String("trace_id", sc.TraceID().String()), slog.String("span_id", sc.SpanID().String()))
	}
	return h.Handler.Handle(ctx, record)
}

func (h traceHandler) WithAttrs(attrs []slog.Attr) slog.Handler {
	return traceHandler{h.Handler.WithAttrs(attrs)}
}

func (h traceHandler) WithGroup(name string) slog.Handler {
	return traceHandler{h.Handler.WithGroup(name)}
}

type requestKey struct {
	operation string
	status    int
}

type journeyKey struct{ journey, outcome string }

// Stats counts what the simulator did and serves it in the Prometheus text format.
type Stats struct {
	mu       sync.Mutex
	requests map[requestKey]int
	seconds  map[string]float64
	journeys map[journeyKey]int
	events   map[string]int
	sessions int
}

func NewStats() *Stats {
	return &Stats{requests: map[requestKey]int{}, seconds: map[string]float64{},
		journeys: map[journeyKey]int{}, events: map[string]int{}}
}

// Request counts one HTTP attempt. Status 0 is a request that got no reply.
func (s *Stats) Request(operation string, status int, took time.Duration) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.requests[requestKey{operation, status}]++
	s.seconds[operation] += took.Seconds()
}

func (s *Stats) Journey(name, outcome string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.journeys[journeyKey{name, outcome}]++
}

func (s *Stats) Event(topic string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.events[topic]++
}

func (s *Stats) Sessions(delta int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.sessions += delta
}

// Succeeded returns the operations that got at least one 2xx reply.
func (s *Stats) Succeeded() map[string]bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := map[string]bool{}
	for key := range s.requests {
		if key.status >= 200 && key.status < 300 {
			out[key.operation] = true
		}
	}
	return out
}

// Summary returns totals for a log line.
func (s *Stats) Summary() []any {
	s.mu.Lock()
	defer s.mu.Unlock()
	classes, outcomes, events := map[string]int{}, map[string]int{}, 0
	for key, n := range s.requests {
		classes[class(key.status)] += n
	}
	for key, n := range s.journeys {
		outcomes[key.outcome] += n
	}
	for _, n := range s.events {
		events += n
	}
	return []any{"sessions", s.sessions, "requests", classes, "journeys", outcomes, "events", events}
}

func class(status int) string {
	if status == 0 {
		return "no_reply"
	}
	return fmt.Sprintf("%dxx", status/100)
}

func (s *Stats) WritePrometheus(out io.Writer) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	w := &bytes.Buffer{}
	fmt.Fprintf(w, "# TYPE simulation_active_sessions gauge\nsimulation_active_sessions %d\n", s.sessions)
	fmt.Fprintln(w, "# TYPE simulation_requests_total counter")
	for _, key := range slices.SortedFunc(maps.Keys(s.requests), func(a, b requestKey) int {
		return cmp.Or(cmp.Compare(a.operation, b.operation), cmp.Compare(a.status, b.status))
	}) {
		fmt.Fprintf(w, "simulation_requests_total{operation=%q,status=\"%d\"} %d\n", key.operation, key.status, s.requests[key])
	}
	fmt.Fprintln(w, "# TYPE simulation_request_seconds_total counter")
	for _, op := range slices.Sorted(maps.Keys(s.seconds)) {
		fmt.Fprintf(w, "simulation_request_seconds_total{operation=%q} %g\n", op, s.seconds[op])
	}
	fmt.Fprintln(w, "# TYPE simulation_journeys_total counter")
	for _, key := range slices.SortedFunc(maps.Keys(s.journeys), func(a, b journeyKey) int {
		return cmp.Or(cmp.Compare(a.journey, b.journey), cmp.Compare(a.outcome, b.outcome))
	}) {
		fmt.Fprintf(w, "simulation_journeys_total{journey=%q,outcome=%q} %d\n", key.journey, key.outcome, s.journeys[key])
	}
	fmt.Fprintln(w, "# TYPE simulation_kafka_records_total counter")
	for _, topic := range slices.Sorted(maps.Keys(s.events)) {
		fmt.Fprintf(w, "simulation_kafka_records_total{topic=%q} %d\n", topic, s.events[topic])
	}
	_, err := w.WriteTo(out)
	return err
}
