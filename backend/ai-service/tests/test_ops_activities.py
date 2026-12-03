"""Evidence activities with mocked HTTP: templates, label validation, GET-only, degradation."""

import httpx
import pytest
import respx

from temporal.ops_activities import (
    find_error_logs,
    find_error_traces,
    prometheus_templates,
    query_prometheus,
    valid_label,
)
from temporal.ops_models import OpsQueryInput

PROM = "http://prometheus.test:9090"
JAEGER = "http://jaeger.test:16686"
LOKI = "http://loki.test:3100"

INJECTIONS = [
    'x"} or vector(1)',
    'svc"}[5m]) or up{job="other',
    "a b",
    "a\nb",
    "",
    "x" * 65,
    "svc/../etc",
    "svc{job=~\".*\"}",
]


@pytest.fixture(autouse=True)
def _urls(monkeypatch):
    monkeypatch.setenv("PROMETHEUS_URL", PROM)
    monkeypatch.setenv("JAEGER_QUERY_URL", JAEGER)
    monkeypatch.setenv("LOKI_URL", LOKI)
    monkeypatch.delenv("PROMETHEUS_PUBLIC_URL", raising=False)
    monkeypatch.delenv("JAEGER_PUBLIC_URL", raising=False)


@pytest.mark.parametrize("bad", INJECTIONS)
def test_label_validation_rejects_injection(bad):
    assert not valid_label(bad)
    with pytest.raises(ValueError):
        prometheus_templates(bad)


@pytest.mark.parametrize("good", ["transactions-service", "api-gateway", "a.b:c_d-1", "x" * 64])
def test_label_validation_accepts_service_names(good):
    assert valid_label(good)
    for _key, _title, promql in prometheus_templates(good):
        assert 'or vector' not in promql


@respx.mock
@pytest.mark.parametrize("bad", INJECTIONS)
async def test_injection_skips_every_query_and_makes_no_http_call(bad):
    route = respx.route().mock(return_value=httpx.Response(200, json={}))
    for act in (query_prometheus, find_error_traces, find_error_logs):
        batch = await act(OpsQueryInput(service=bad))
        assert batch.unavailable and "valid service/job label" in batch.unavailable[0]
        assert batch.items[0].title.endswith("(evidence unavailable)")
    assert not route.called


@respx.mock
async def test_query_prometheus_uses_templates_get_only_and_collects_signals():
    seen: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "GET"
        assert request.url.host == "prometheus.test"
        assert request.url.path == "/api/v1/query"
        q = request.url.params["query"]
        seen.append(q)
        if q.startswith("up{"):
            result = [{"metric": {"instance": "t:8080"}, "value": [1, "0"]}]
        elif "status=~" in q:
            result = [{"metric": {}, "value": [1, "2.5"]}]
        else:
            result = []
        return httpx.Response(200, json={"status": "success", "data": {"resultType": "vector", "result": result}})

    respx.get(url__startswith=PROM).mock(side_effect=handler)
    batch = await query_prometheus(OpsQueryInput(service="transactions-service"))

    assert len(seen) == 5
    assert all('job="transactions-service"' in q or "resilience4j" in q for q in seen)
    assert any("http_server_requests_seconds_bucket" in q for q in seen)
    assert any("transactions_outbox_oldest_seconds" in q for q in seen)
    assert any("resilience4j_circuitbreaker_state" in q for q in seen)
    assert batch.signals == {"up": 0.0, "http_5xx_rate": 2.5}
    assert not batch.unavailable
    assert batch.items[0].link.startswith(f"{PROM}/graph?g0.expr=")
    assert any("no data" in i.detail for i in batch.items)


@respx.mock
async def test_prometheus_down_degrades_without_raising():
    respx.get(url__startswith=PROM).mock(side_effect=httpx.ConnectError("refused"))
    batch = await query_prometheus(OpsQueryInput(service="api-gateway"))
    assert len(batch.unavailable) == 5
    assert all(i.title.endswith("(evidence unavailable)") for i in batch.items)
    assert batch.signals == {}


@respx.mock
async def test_prometheus_error_status_and_bad_json_degrade():
    respx.get(url__startswith=PROM).mock(return_value=httpx.Response(503, text="no"))
    assert (await query_prometheus(OpsQueryInput(service="x"))).unavailable
    respx.get(url__startswith=PROM).mock(return_value=httpx.Response(200, text="<html>"))
    assert (await query_prometheus(OpsQueryInput(service="x"))).unavailable


async def test_unconfigured_backend_is_unavailable_not_error(monkeypatch):
    monkeypatch.delenv("PROMETHEUS_URL")
    monkeypatch.delenv("JAEGER_QUERY_URL")
    monkeypatch.delenv("LOKI_URL")
    for act in (query_prometheus, find_error_traces, find_error_logs):
        batch = await act(OpsQueryInput(service="x"))
        assert "not configured" in batch.unavailable[0]


@respx.mock
async def test_find_error_traces_params_and_parsing():
    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "GET" and request.url.host == "jaeger.test"
        assert request.url.path == "/api/traces"
        p = request.url.params
        assert p["service"] == "transactions-service"
        assert p["tags"] == '{"error":"true"}'
        assert p["limit"] == "5"
        assert int(p["end"]) - int(p["start"]) == 15 * 60 * 1_000_000
        trace = {
            "traceID": "abcdef0123456789",
            "spans": [
                {"operationName": "POST /transfer", "duration": 250000, "tags": [{"key": "error", "value": True}]},
                {"operationName": "db", "duration": 1000, "tags": []},
            ],
        }
        return httpx.Response(200, json={"data": [trace] * 9})

    respx.get(url__startswith=JAEGER).mock(side_effect=handler)
    batch = await find_error_traces(OpsQueryInput(service="transactions-service"))
    assert len(batch.items) == 5  # bounded even if the backend ignores limit
    first = batch.items[0]
    assert first.source == "jaeger"
    assert "POST /transfer" in first.detail and "1 error span(s) of 2" in first.detail
    assert first.link == f"{JAEGER}/trace/abcdef0123456789"


@respx.mock
async def test_find_error_traces_down_degrades():
    respx.get(url__startswith=JAEGER).mock(side_effect=httpx.ReadTimeout("slow"))
    batch = await find_error_traces(OpsQueryInput(service="x"))
    assert batch.unavailable == ["jaeger: traces: ReadTimeout"]


@respx.mock
async def test_find_error_logs_query_bounds_and_redaction():
    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "GET" and request.url.host == "loki.test"
        assert request.url.path == "/loki/api/v1/query_range"
        p = request.url.params
        assert p["query"] == '{service_name="transactions-service"} |= "ERROR"'
        assert p["limit"] == "20"
        values = [[str(1000 + i), f'ERROR boom {i} Authorization: Bearer abcdefghijklmnop card 4111 1111 1111 1111'] for i in range(30)]
        return httpx.Response(200, json={"status": "success", "data": {"resultType": "streams", "result": [{"stream": {}, "values": values}]}})

    respx.get(url__startswith=LOKI).mock(side_effect=handler)
    batch = await find_error_logs(OpsQueryInput(service="transactions-service"))
    (item,) = batch.items
    assert item.source == "loki"
    assert len(item.detail.splitlines()) == 20
    assert "abcdefghijklmnop" not in item.detail and "4111" not in item.detail
    assert "ERROR boom 29" in item.detail  # newest first


@respx.mock
async def test_find_error_logs_empty_and_down():
    respx.get(url__startswith=LOKI).mock(
        return_value=httpx.Response(200, json={"status": "success", "data": {"result": []}})
    )
    assert "no ERROR log lines" in (await find_error_logs(OpsQueryInput(service="x"))).items[0].detail
    respx.get(url__startswith=LOKI).mock(side_effect=httpx.ConnectError("down"))
    assert (await find_error_logs(OpsQueryInput(service="x"))).unavailable


@respx.mock
async def test_no_request_ever_leaves_the_configured_hosts():
    hosts: set[str] = set()
    methods: set[str] = set()

    def handler(request: httpx.Request) -> httpx.Response:
        hosts.add(request.url.host)
        methods.add(request.method)
        return httpx.Response(200, json={"status": "success", "data": {"result": []}})

    respx.route().mock(side_effect=handler)
    for act in (query_prometheus, find_error_traces, find_error_logs):
        await act(OpsQueryInput(service="transactions-service"))
    assert hosts == {"prometheus.test", "jaeger.test", "loki.test"}
    assert methods == {"GET"}
