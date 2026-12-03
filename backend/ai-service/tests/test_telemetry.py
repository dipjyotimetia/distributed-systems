import io
import json
import logging

from opentelemetry.sdk.trace import TracerProvider
from temporalio.contrib.opentelemetry import TracingInterceptor

from telemetry import configure_logging, temporal_interceptors


def test_json_logs_carry_the_active_trace_context(monkeypatch):
    monkeypatch.delenv("OTEL_SDK_DISABLED", raising=False)  # conftest disables the SDK
    stream = io.StringIO()
    configure_logging("ai-test", stream=stream)
    tracer = TracerProvider().get_tracer("test")
    with tracer.start_as_current_span("request") as span:
        logging.getLogger("t").info("inside %s", "span")
    logging.getLogger("t").info("outside")

    inside, outside = (json.loads(line) for line in stream.getvalue().splitlines())
    context = span.get_span_context()
    assert inside["msg"] == "inside span"
    assert inside["service"] == "ai-test"
    assert inside["trace_id"] == format(context.trace_id, "032x")
    assert inside["span_id"] == format(context.span_id, "016x")
    assert "trace_id" not in outside


def test_temporal_clients_get_the_tracing_interceptor():
    assert any(isinstance(i, TracingInterceptor) for i in temporal_interceptors())
