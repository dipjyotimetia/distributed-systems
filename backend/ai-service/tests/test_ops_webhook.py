"""Ops webhook auth, firing vs resolved, id derivation/dedupe, and ADMIN-only reads."""

import base64
import hashlib
import hmac
import json
import time

import pytest
from fastapi.testclient import TestClient

import ops_api
from main import app
from temporal import ops_client

TOKEN = "dev-only-ops-webhook-token-not-for-production"
JWT_SECRET = "unit-test-jwt-secret-with-enough-length-0123456789"


def _b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def make_jwt(roles="USER", exp_offset=300, secret=JWT_SECRET, alg="HS256"):
    header = _b64(json.dumps({"alg": alg, "typ": "JWT"}).encode())
    payload = _b64(json.dumps({"sub": "u", "userId": 7, "roles": roles, "iss": "banking-user-service", "aud": "banking-api", "exp": int(time.time()) + exp_offset}).encode())
    sig = _b64(hmac.new(secret.encode(), f"{header}.{payload}".encode(), hashlib.sha256).digest())
    return f"{header}.{payload}.{sig}"


def alert(status="firing", fingerprint="abc123def456", starts="2026-12-03T10:00:00.123456789Z", **labels):
    base = {"alertname": "FinancialOutboxStalled", "severity": "critical", "service": "transactions-service"}
    base.update(labels)
    return {
        "status": status,
        "labels": base,
        "annotations": {"summary": "Outbox stalled"},
        "startsAt": starts,
        "fingerprint": fingerprint,
    }


def payload(*alerts):
    return {"version": "4", "status": "firing", "alerts": list(alerts)}


@pytest.fixture
def client(monkeypatch):
    monkeypatch.setenv("OPS_WEBHOOK_TOKEN", TOKEN)
    monkeypatch.setenv("JWT_SECRET", JWT_SECRET)
    return TestClient(app, raise_server_exceptions=False)


@pytest.fixture
def started(monkeypatch):
    """Fake Temporal: records starts and reports duplicates like REJECT_DUPLICATE does."""
    seen: dict[str, object] = {}

    async def fake_start(inp):
        if inp.incident_id in seen:
            return False
        seen[inp.incident_id] = inp
        return True

    monkeypatch.setattr(ops_client, "start_ops_triage", fake_start)
    return seen


def post(client, body, token=TOKEN):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    return client.post("/api/v1/ops/alerts", json=body, headers=headers)


def test_webhook_503_when_token_unset(monkeypatch, started):
    monkeypatch.delenv("OPS_WEBHOOK_TOKEN", raising=False)
    c = TestClient(app, raise_server_exceptions=False)
    assert post(c, payload(alert())).status_code == 503
    assert started == {}


def test_webhook_rejects_missing_and_wrong_token(client, started):
    assert post(client, payload(alert()), token=None).status_code == 401
    assert post(client, payload(alert()), token="wrong").status_code == 401
    r = client.post("/api/v1/ops/alerts", json=payload(alert()), headers={"Authorization": f"Basic {TOKEN}"})
    assert r.status_code == 401
    assert started == {}


def test_webhook_unauthenticated_request_with_bad_body_is_401_not_422(client):
    r = client.post("/api/v1/ops/alerts", content=b"not json")
    assert r.status_code == 401


def test_webhook_accepts_right_token_and_starts_firing_only(client, started):
    r = post(client, payload(alert(), alert(status="resolved", fingerprint="zzz999")))
    assert r.status_code == 202
    body = r.json()
    assert body["skipped"] == 1
    assert body["started"] == ["ops-incident-abc123def456-1796292000"]
    wf_input = started[body["started"][0]]
    assert wf_input.alert_name == "FinancialOutboxStalled"
    assert wf_input.service == "transactions-service"
    assert wf_input.severity == "critical"


def test_webhook_dedupes_by_fingerprint_and_starts_at(client, started):
    first = post(client, payload(alert())).json()
    again = post(client, payload(alert())).json()
    assert first["started"] and again == {"started": [], "skipped": 1}
    # Same fingerprint, new firing episode (different startsAt) is a new incident.
    later = post(client, payload(alert(starts="2026-12-03T11:00:00Z"))).json()
    assert later["started"] == ["ops-incident-abc123def456-1796295600"]


def test_incident_id_derivation_and_bad_fingerprint():
    assert ops_api.incident_id_for(alert(starts="2026-12-03T10:00:00Z")) == "ops-incident-abc123def456-1796292000"
    assert ops_api.incident_id_for(alert(starts="2026-12-03T12:00:00+02:00")) == "ops-incident-abc123def456-1796292000"
    with pytest.raises(ValueError):
        ops_api.incident_id_for(alert(fingerprint="bad/../id"))
    with pytest.raises(ValueError):
        ops_api.incident_id_for(alert(starts="garbage"))


def test_webhook_skips_unusable_alert_without_failing_others(client, started):
    body = payload(alert(fingerprint="bad/id"), alert(fingerprint="good1"))
    r = post(client, body)
    assert r.status_code == 202
    assert len(r.json()["started"]) == 1 and r.json()["skipped"] == 1


def test_webhook_503_when_temporal_down(client, monkeypatch):
    async def boom(inp):
        raise RuntimeError("temporal down")

    monkeypatch.setattr(ops_client, "start_ops_triage", boom)
    assert post(client, payload(alert())).status_code == 503


def test_webhook_400_when_alerts_missing(client, started):
    assert post(client, {"version": "4"}).status_code == 400


# --- reads ----------------------------------------------------------------------------------------


@pytest.fixture
def store(monkeypatch):
    calls = {"list": 0, "get": 0}

    async def fake_list(limit):
        calls["list"] += 1
        return [{"incidentId": "ops-incident-x-1", "status": "COMPLETED", "brief": None}]

    async def fake_get(incident_id):
        calls["get"] += 1
        return {"incidentId": incident_id, "status": "RUNNING", "brief": None} if incident_id.endswith("-1") else None

    monkeypatch.setattr(ops_client, "list_incidents", fake_list)
    monkeypatch.setattr(ops_client, "get_incident", fake_get)
    return calls


def bearer(token):
    return {"Authorization": f"Bearer {token}"}


@pytest.mark.parametrize("path", ["/api/v1/ops/incidents", "/api/v1/ops/incidents/ops-incident-x-1"])
def test_reads_require_admin(client, store, path):
    assert client.get(path).status_code == 401
    assert client.get(path, headers=bearer("junk")).status_code == 401
    assert client.get(path, headers=bearer(make_jwt(secret="other-secret-other-secret-other-secret"))).status_code == 401
    assert client.get(path, headers=bearer(make_jwt(exp_offset=-10, roles="ADMIN"))).status_code == 401
    assert client.get(path, headers=bearer(make_jwt(alg="none", roles="ADMIN"))).status_code == 401
    assert client.get(path, headers=bearer(make_jwt(roles="USER"))).status_code == 403
    assert client.get(path, headers=bearer(make_jwt(roles="USER,ADMIN"))).status_code == 200
    assert client.get(path, headers=bearer(make_jwt(roles="ROLE_ADMIN"))).status_code == 200


def test_reads_503_when_jwt_secret_unset(client, store, monkeypatch):
    monkeypatch.delenv("JWT_SECRET", raising=False)
    assert client.get("/api/v1/ops/incidents", headers=bearer(make_jwt(roles="ADMIN"))).status_code == 503
    assert store["list"] == 0


def test_get_incident_404_for_non_incident_ids_without_touching_temporal(client, store):
    h = bearer(make_jwt(roles="ADMIN"))
    assert client.get("/api/v1/ops/incidents/banking-agent-123", headers=h).status_code == 404
    assert client.get("/api/v1/ops/incidents/ops-incident-unknown-2", headers=h).status_code == 404
    assert client.get("/api/v1/ops/incidents/ops-incident-ok-1", headers=h).json()["status"] == "RUNNING"
    assert store["get"] == 2  # banking-agent-123 never reached the store


def test_list_limit_bounds(client, store):
    h = bearer(make_jwt(roles="ADMIN"))
    assert client.get("/api/v1/ops/incidents?limit=0", headers=h).status_code == 422
    assert client.get("/api/v1/ops/incidents?limit=51", headers=h).status_code == 422
    assert client.get("/api/v1/ops/incidents?limit=5", headers=h).status_code == 200
