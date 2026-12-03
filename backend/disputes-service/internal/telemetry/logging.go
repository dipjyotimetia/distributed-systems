package telemetry

import (
	"context"
	"io"
	"log/slog"
	"os"
	"strings"

	"go.opentelemetry.io/otel/trace"
)

// InitLogging makes a JSON slog handler the process default. Each record carries the
// service name, and trace_id/span_id whenever the call passes a context with an active span
// (slog.InfoContext and friends), so Loki/Grafana can link a log line to its Jaeger trace.
// The stdlib log package is routed through it too, so log.Printf lines become JSON records.
// LOG_LEVEL accepts debug, info, warn or error (default info).
func InitLogging(defaultService string) {
	SetLogOutput(os.Stdout, defaultService)
}

// SetLogOutput is InitLogging with an explicit writer (used by tests).
func SetLogOutput(w io.Writer, defaultService string) {
	service := os.Getenv("OTEL_SERVICE_NAME")
	if service == "" {
		service = defaultService
	}
	level := slog.LevelInfo
	_ = level.UnmarshalText([]byte(strings.TrimSpace(os.Getenv("LOG_LEVEL"))))
	handler := TraceHandler{slog.NewJSONHandler(w, &slog.HandlerOptions{Level: level})}
	slog.SetDefault(slog.New(handler).With(slog.String("service", service)))
}

// TraceHandler adds trace_id and span_id from the record's context.
type TraceHandler struct{ slog.Handler }

func (h TraceHandler) Handle(ctx context.Context, record slog.Record) error {
	if sc := trace.SpanContextFromContext(ctx); sc.IsValid() {
		record.AddAttrs(slog.String("trace_id", sc.TraceID().String()), slog.String("span_id", sc.SpanID().String()))
	}
	return h.Handler.Handle(ctx, record)
}

func (h TraceHandler) WithAttrs(attrs []slog.Attr) slog.Handler {
	return TraceHandler{h.Handler.WithAttrs(attrs)}
}

func (h TraceHandler) WithGroup(name string) slog.Handler {
	return TraceHandler{h.Handler.WithGroup(name)}
}
