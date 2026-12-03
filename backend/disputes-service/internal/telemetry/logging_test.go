package telemetry

import (
	"bytes"
	"context"
	"encoding/json"
	"log"
	"log/slog"
	"testing"

	"go.opentelemetry.io/otel/trace"
)

func TestLogsCarryTraceContext(t *testing.T) {
	previous := slog.Default()
	t.Cleanup(func() { slog.SetDefault(previous) })
	var out bytes.Buffer
	t.Setenv("OTEL_SERVICE_NAME", "svc-under-test")
	SetLogOutput(&out, "fallback")

	sc := trace.NewSpanContext(trace.SpanContextConfig{
		TraceID:    trace.TraceID{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16},
		SpanID:     trace.SpanID{1, 2, 3, 4, 5, 6, 7, 8},
		TraceFlags: trace.FlagsSampled,
	})
	slog.InfoContext(trace.ContextWithSpanContext(context.Background(), sc), "with span")
	var record map[string]any
	if err := json.Unmarshal(out.Bytes(), &record); err != nil {
		t.Fatalf("log line is not JSON: %v: %s", err, out.String())
	}
	if record["trace_id"] != sc.TraceID().String() || record["span_id"] != sc.SpanID().String() {
		t.Fatalf("trace context missing: %v", record)
	}
	if record["service"] != "svc-under-test" {
		t.Fatalf("service = %v", record["service"])
	}

	out.Reset()
	log.Print("stdlib line")
	record = map[string]any{}
	if err := json.Unmarshal(out.Bytes(), &record); err != nil {
		t.Fatalf("stdlib log is not routed through slog: %v: %s", err, out.String())
	}
	if _, ok := record["trace_id"]; ok {
		t.Fatalf("unexpected trace_id without a span: %v", record)
	}
}
