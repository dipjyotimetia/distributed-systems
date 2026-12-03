"""OpenTelemetry and logging setup shared by the API process (main.py) and the Temporal worker.

* Traces: OTLP over HTTP/protobuf to ``{OTEL_EXPORTER_OTLP_ENDPOINT}/v1/traces`` (the Compose and
  Kubernetes collectors listen on :4318). ``OTEL_SDK_DISABLED=true`` keeps the no-op provider.
* Outbound calls carry ``traceparent``: httpx (LLM providers, knowledge-service), urllib3 (the
  generated accounts/transactions/disputes REST clients) and gRPC (disputes research).
* Logs: one JSON object per line on stdout with ``service``, ``trace_id`` and ``span_id`` taken from
  the active span, so Loki/Grafana can jump from a log line to its Jaeger trace.
"""

from __future__ import annotations

import atexit
import json
import logging
import os
import sys
from datetime import datetime, timezone

from opentelemetry import trace

_initialized = False


class JsonFormatter(logging.Formatter):
    """Formats records as JSON and adds the active span's trace context."""

    def __init__(self, service: str) -> None:
        super().__init__()
        self.service = service

    def format(self, record: logging.LogRecord) -> str:
        payload: dict[str, object] = {
            "time": datetime.fromtimestamp(record.created, tz=timezone.utc).isoformat(timespec="milliseconds"),
            "level": record.levelname,
            "logger": record.name,
            "msg": record.getMessage(),
            "service": self.service,
        }
        span_context = trace.get_current_span().get_span_context()
        if span_context.is_valid:
            payload["trace_id"] = format(span_context.trace_id, "032x")
            payload["span_id"] = format(span_context.span_id, "016x")
        if record.exc_info:
            payload["exception"] = self.formatException(record.exc_info)
        return json.dumps(payload, default=str)


def configure_logging(service: str, stream=None) -> None:
    """Routes the root logger (and uvicorn's) through the JSON formatter."""
    handler = logging.StreamHandler(stream or sys.stdout)
    handler.setFormatter(JsonFormatter(service))
    root = logging.getLogger()
    root.handlers[:] = [handler]
    root.setLevel(os.environ.get("LOG_LEVEL", "INFO").upper())
    for name in ("uvicorn", "uvicorn.error", "uvicorn.access"):
        uvicorn_logger = logging.getLogger(name)
        uvicorn_logger.handlers[:] = []
        uvicorn_logger.propagate = True


def _resource_attributes(service: str) -> dict[str, str]:
    attributes = {
        key.strip(): value.strip()
        for item in os.environ.get("OTEL_RESOURCE_ATTRIBUTES", "service.namespace=banking-app").split(",")
        if "=" in item
        for key, value in [item.split("=", 1)]
    }
    attributes["service.name"] = service
    return attributes


def init_telemetry(default_service: str) -> str:
    """Configures tracing, client instrumentation and JSON logging once per process.

    Returns the service name in use (``OTEL_SERVICE_NAME`` or ``default_service``).
    """
    global _initialized
    service = os.environ.get("OTEL_SERVICE_NAME", default_service)
    configure_logging(service)
    if _initialized:
        return service
    _initialized = True

    if os.environ.get("OTEL_SDK_DISABLED", "").lower() != "true":
        from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
        from opentelemetry.sdk.resources import Resource
        from opentelemetry.sdk.trace import TracerProvider
        from opentelemetry.sdk.trace.export import BatchSpanProcessor

        endpoint = os.environ.get("OTEL_EXPORTER_OTLP_ENDPOINT", "http://otel-collector.observability:4318")
        provider = TracerProvider(resource=Resource.create(_resource_attributes(service)))
        provider.add_span_processor(BatchSpanProcessor(OTLPSpanExporter(endpoint=f"{endpoint.rstrip('/')}/v1/traces")))
        trace.set_tracer_provider(provider)
        # Flush the last batch on exit instead of dropping it.
        atexit.register(provider.shutdown)

    from opentelemetry.instrumentation.grpc import GrpcInstrumentorClient
    from opentelemetry.instrumentation.httpx import HTTPXClientInstrumentor
    from opentelemetry.instrumentation.urllib3 import URLLib3Instrumentor

    HTTPXClientInstrumentor().instrument()
    URLLib3Instrumentor().instrument()
    GrpcInstrumentorClient().instrument()
    return service


def temporal_interceptors() -> list:
    """Temporal client interceptors. TracingInterceptor propagates the caller's span into
    start_workflow and, on the worker (which inherits the client's interceptors), parents the
    workflow and activity spans under it."""
    from temporalio.contrib.opentelemetry import TracingInterceptor

    return [TracingInterceptor()]
