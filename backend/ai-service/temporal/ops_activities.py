"""Read-only evidence activities for the ops incident triage copilot.

Safety properties (also covered by tests):
* GET only, and only to the configured PROMETHEUS_URL / JAEGER_QUERY_URL / LOKI_URL.
* Fixed query templates. The only variable is the service label, validated against
  ``^[a-zA-Z0-9_.:-]{1,64}$``; an invalid value skips the query and records why.
* Bounded results, short timeouts, no redirects.
* A backend that is down or answers badly degrades to "evidence unavailable"; the activities
  never raise for backend problems, so the workflow still produces a brief.
"""

from __future__ import annotations

import json
import os
import re
import time
from typing import Any
from urllib.parse import quote

import httpx
from temporalio import activity

from temporal.ops_models import EvidenceItem, OpsEvidenceBatch, OpsQueryInput

LABEL_RE = re.compile(r"^[a-zA-Z0-9_.:-]{1,64}$")
HTTP_TIMEOUT = httpx.Timeout(5.0, connect=2.0)
LOOKBACK_SECONDS = 15 * 60
MAX_PROM_SERIES = 10
MAX_TRACES = 5
MAX_LOG_LINES = 20
MAX_LINE_CHARS = 300
MAX_DETAIL_CHARS = 2000
TRACE_ID_RE = re.compile(r"^[0-9a-fA-F]{1,64}$")

_REDACTIONS = [
    (re.compile(r"(?i)bearer\s+[A-Za-z0-9._~+/=-]{8,}"), "Bearer [redacted]"),
    (re.compile(r"\b(?:\d[ -]?){13,19}\b"), "[redacted-number]"),
    (re.compile(r"(?i)(password|secret|token|api[_-]?key)(\"?\s*[:=]\s*\"?)[^\s\",;]+"), r"\1\2[redacted]"),
]


def valid_label(value: str | None) -> bool:
    return bool(value) and LABEL_RE.fullmatch(value) is not None


def _base(env: str) -> str | None:
    value = os.environ.get(env, "").strip().rstrip("/")
    return value or None


def _public(public_env: str, base_env: str) -> str:
    return _base(public_env) or _base(base_env) or ""


def _redact(text: str) -> str:
    for pattern, repl in _REDACTIONS:
        text = pattern.sub(repl, text)
    return text


def _trim(text: str, limit: int) -> str:
    text = " ".join(text.split())
    return text if len(text) <= limit else text[: limit - 1] + "…"


def _unavailable(source: str, title: str, reason: str) -> EvidenceItem:
    return EvidenceItem(source=source, title=f"{title} (evidence unavailable)", detail=reason)


# --- Prometheus -------------------------------------------------------------------------------


def prometheus_templates(service: str) -> list[tuple[str, str, str]]:
    """Fixed instant-query templates: (key, title, promql). ``service`` must be validated."""
    if not LABEL_RE.fullmatch(service):
        raise ValueError("invalid service label")
    rx = service.replace(".", "\\\\.")  # the only RE2-special char the label set allows
    return [
        ("up", "Scrape target up", f'up{{job="{service}"}}'),
        (
            "http_5xx_rate",
            "HTTP 5xx rate (req/s, 5m)",
            f'sum(rate(http_server_requests_seconds_count{{job="{service}",status=~"5.."}}[5m]))',
        ),
        (
            "http_p95_seconds",
            "HTTP p95 latency (s, 5m)",
            "histogram_quantile(0.95, sum by (le) "
            f'(rate(http_server_requests_seconds_bucket{{job="{service}"}}[5m])))',
        ),
        (
            "outbox_oldest_seconds",
            "Outbox oldest unpublished row (s)",
            f'max(transactions_outbox_oldest_seconds{{job="{service}"}} '
            f'or payments_outbox_oldest_seconds{{job="{service}"}})',
        ),
        (
            "circuit_breaker_open",
            "Open circuit breakers (gateway)",
            f'max by (name) (resilience4j_circuitbreaker_state{{state="open",name=~".*{rx}.*"}})',
        ),
    ]


def _format_series(result: list[dict[str, Any]]) -> tuple[str, float | None]:
    parts: list[str] = []
    top: float | None = None
    for series in result[:MAX_PROM_SERIES]:
        try:
            value = float(series["value"][1])
        except (KeyError, IndexError, TypeError, ValueError):
            continue
        if value != value:  # NaN (e.g. quantile over no traffic)
            continue
        if top is None or value > top:
            top = value
        metric = series.get("metric") or {}
        label = ",".join(f"{k}={v}" for k, v in sorted(metric.items()) if k in {"instance", "name"})
        parts.append(f"{label or 'value'}: {value:.4g}")
    return "; ".join(parts), top


@activity.defn(name="queryPrometheus")
async def query_prometheus(inp: OpsQueryInput) -> OpsEvidenceBatch:
    batch = OpsEvidenceBatch()
    base = _base("PROMETHEUS_URL")
    if not base:
        batch.unavailable.append("prometheus: PROMETHEUS_URL not configured")
        batch.items.append(_unavailable("prometheus", "Metrics", "PROMETHEUS_URL is not configured"))
        return batch
    if not valid_label(inp.service):
        reason = "alert has no valid service/job label; metric queries skipped"
        batch.unavailable.append(f"prometheus: {reason}")
        batch.items.append(_unavailable("prometheus", "Metrics", reason))
        return batch

    link_base = _public("PROMETHEUS_PUBLIC_URL", "PROMETHEUS_URL")
    async with httpx.AsyncClient(timeout=HTTP_TIMEOUT, follow_redirects=False) as client:
        for key, title, promql in prometheus_templates(inp.service):
            link = f"{link_base}/graph?g0.expr={quote(promql)}&g0.tab=0" if link_base else ""
            try:
                resp = await client.get(f"{base}/api/v1/query", params={"query": promql})
                resp.raise_for_status()
                body = resp.json()
                if body.get("status") != "success":
                    raise ValueError(f"status={body.get('status')}")
                result = body["data"]["result"]
            except Exception as exc:  # noqa: BLE001 - every failure degrades to unavailable
                reason = f"{key}: {type(exc).__name__}"
                batch.unavailable.append(f"prometheus: {reason}")
                batch.items.append(_unavailable("prometheus", title, reason))
                continue
            text, top = _format_series(result)
            if not text:
                batch.items.append(
                    EvidenceItem("prometheus", title, "no data (series absent for this service)", link)
                )
                continue
            if top is not None:
                batch.signals[key] = top
            batch.items.append(EvidenceItem("prometheus", title, _trim(text, MAX_DETAIL_CHARS), link))
    return batch


# --- Jaeger -----------------------------------------------------------------------------------


@activity.defn(name="findErrorTraces")
async def find_error_traces(inp: OpsQueryInput) -> OpsEvidenceBatch:
    batch = OpsEvidenceBatch()
    base = _base("JAEGER_QUERY_URL")
    if not base:
        batch.unavailable.append("jaeger: JAEGER_QUERY_URL not configured")
        batch.items.append(_unavailable("jaeger", "Error traces", "JAEGER_QUERY_URL is not configured"))
        return batch
    if not valid_label(inp.service):
        reason = "alert has no valid service/job label; trace search skipped"
        batch.unavailable.append(f"jaeger: {reason}")
        batch.items.append(_unavailable("jaeger", "Error traces", reason))
        return batch

    now_us = int(time.time() * 1_000_000)
    params = {
        "service": inp.service,
        "tags": json.dumps({"error": "true"}, separators=(",", ":")),
        "start": str(now_us - LOOKBACK_SECONDS * 1_000_000),
        "end": str(now_us),
        "limit": str(MAX_TRACES),
    }
    link_base = _public("JAEGER_PUBLIC_URL", "JAEGER_QUERY_URL")
    try:
        async with httpx.AsyncClient(timeout=HTTP_TIMEOUT, follow_redirects=False) as client:
            resp = await client.get(f"{base}/api/traces", params=params)
            resp.raise_for_status()
            traces = resp.json().get("data") or []
            if not isinstance(traces, list) or not all(isinstance(t, dict) for t in traces):
                raise ValueError("unexpected response shape")
    except Exception as exc:  # noqa: BLE001
        reason = f"traces: {type(exc).__name__}"
        batch.unavailable.append(f"jaeger: {reason}")
        batch.items.append(_unavailable("jaeger", "Error traces", reason))
        return batch

    if not traces:
        batch.items.append(EvidenceItem("jaeger", "Error traces (last 15m)", "no error traces found"))
        return batch
    for trace in traces[:MAX_TRACES]:
        trace_id = str(trace.get("traceID", ""))
        spans = trace.get("spans") or []
        error_spans = [
            s
            for s in spans
            if any(t.get("key") == "error" and str(t.get("value")).lower() == "true" for t in s.get("tags") or [])
        ]
        first = (error_spans or spans or [{}])[0]
        op = first.get("operationName", "unknown operation")
        micros = int(first.get("duration", 0) or 0)
        detail = f"{len(error_spans)} error span(s) of {len(spans)}; first: {op} ({micros / 1000:.0f} ms)"
        link = f"{link_base}/trace/{trace_id}" if link_base and TRACE_ID_RE.fullmatch(trace_id) else ""
        batch.items.append(
            EvidenceItem("jaeger", f"Error trace {trace_id[:16]}", _trim(_redact(detail), 400), link)
        )
    return batch


# --- Loki -------------------------------------------------------------------------------------


@activity.defn(name="findErrorLogs")
async def find_error_logs(inp: OpsQueryInput) -> OpsEvidenceBatch:
    batch = OpsEvidenceBatch()
    base = _base("LOKI_URL")
    if not base:
        batch.unavailable.append("loki: LOKI_URL not configured")
        batch.items.append(_unavailable("loki", "Error logs", "LOKI_URL is not configured"))
        return batch
    if not valid_label(inp.service):
        reason = "alert has no valid service/job label; log search skipped"
        batch.unavailable.append(f"loki: {reason}")
        batch.items.append(_unavailable("loki", "Error logs", reason))
        return batch

    now_ns = time.time_ns()
    params = {
        "query": f'{{service_name="{inp.service}"}} |= "ERROR"',
        "start": str(now_ns - LOOKBACK_SECONDS * 1_000_000_000),
        "end": str(now_ns),
        "limit": str(MAX_LOG_LINES),
        "direction": "backward",
    }
    try:
        async with httpx.AsyncClient(timeout=HTTP_TIMEOUT, follow_redirects=False) as client:
            resp = await client.get(f"{base}/loki/api/v1/query_range", params=params)
            resp.raise_for_status()
            streams = resp.json()["data"]["result"]
            if not isinstance(streams, list) or not all(isinstance(x, dict) for x in streams):
                raise ValueError("unexpected response shape")
    except Exception as exc:  # noqa: BLE001
        reason = f"logs: {type(exc).__name__}"
        batch.unavailable.append(f"loki: {reason}")
        batch.items.append(_unavailable("loki", "Error logs", reason))
        return batch

    lines: list[tuple[int, str]] = []
    for stream in streams:
        for entry in stream.get("values") or []:
            try:
                lines.append((int(entry[0]), str(entry[1])))
            except (IndexError, TypeError, ValueError):
                continue
    lines.sort(reverse=True)
    lines = lines[:MAX_LOG_LINES]
    if not lines:
        batch.items.append(EvidenceItem("loki", "Error logs (last 15m)", "no ERROR log lines found"))
        return batch
    body = "\n".join(_trim(_redact(line), MAX_LINE_CHARS) for _, line in lines)
    batch.items.append(
        EvidenceItem("loki", f"Error logs (last 15m, {len(lines)} line(s))", body[:MAX_DETAIL_CHARS])
    )
    return batch
