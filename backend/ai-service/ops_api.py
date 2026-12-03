"""Ops incident triage HTTP API: Alertmanager webhook plus ADMIN-only incident reads.

Plain FastAPI router (not the generated ai_contract router); documented in
contracts/openapi/ai.yaml under the ``ops-incidents`` tag.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import hmac
import json
import logging
import os
import re
import time
from datetime import datetime, timezone
from typing import Any

from fastapi import APIRouter, Header, Query, Request
from fastapi.responses import JSONResponse

from temporal import ops_client
from temporal.ops_models import INCIDENT_ID_PREFIX, OpsIncidentInput

logger = logging.getLogger(__name__)

router = APIRouter(tags=["ops-incidents"])

MAX_ALERTS_PER_REQUEST = 100
_INCIDENT_ID_RE = re.compile(r"^ops-incident-[A-Za-z0-9_.:-]{1,200}$")
_FRACTION_RE = re.compile(r"(\.\d{6})\d+")


def _problem(status: int, detail: str) -> JSONResponse:
    return JSONResponse({"error": detail}, status_code=status)


# --- auth ---------------------------------------------------------------------------------------


def _bearer(authorization: str | None) -> str | None:
    if not authorization:
        return None
    scheme, _, token = authorization.partition(" ")
    if scheme.lower() != "bearer" or not token.strip():
        return None
    return token.strip()


def webhook_authorized(authorization: str | None, expected: str) -> bool:
    provided = _bearer(authorization)
    if provided is None:
        return False
    return hmac.compare_digest(provided.encode("utf-8"), expected.encode("utf-8"))


def _b64url(part: str) -> bytes:
    return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4))


def jwt_claims(token: str, secret: str, now: float | None = None) -> dict[str, Any] | None:
    """Verify an HS256 access token (signature + exp) and return its claims, else None."""
    try:
        header_b64, payload_b64, sig_b64 = token.split(".")
        header = json.loads(_b64url(header_b64))
        if header.get("alg") != "HS256":
            return None
        expected = hmac.new(secret.encode("utf-8"), f"{header_b64}.{payload_b64}".encode("ascii"), hashlib.sha256).digest()
        if not hmac.compare_digest(expected, _b64url(sig_b64)):
            return None
        claims = json.loads(_b64url(payload_b64))
    except (ValueError, binascii.Error, UnicodeError):
        return None
    if not isinstance(claims, dict):
        return None
    exp = claims.get("exp")
    if not isinstance(exp, (int, float)) or exp <= (now if now is not None else time.time()):
        return None
    return claims


def _has_admin(claims: dict[str, Any]) -> bool:
    roles = claims.get("roles")
    if isinstance(roles, str):
        parts = roles.split(",")
    elif isinstance(roles, list):
        parts = [str(r) for r in roles]
    else:
        return False
    return any(p.strip().removeprefix("ROLE_").upper() == "ADMIN" for p in parts)


def _require_admin(authorization: str | None) -> JSONResponse | None:
    secret = os.environ.get("JWT_SECRET", "")
    if not secret:
        return _problem(503, "JWT validation is not configured")
    token = _bearer(authorization)
    claims = jwt_claims(token, secret) if token else None
    if claims is None:
        return _problem(401, "Valid bearer token required")
    if not _has_admin(claims):
        return _problem(403, "ADMIN role required")
    return None


# --- webhook ------------------------------------------------------------------------------------


def _epoch(starts_at: str) -> int:
    value = _FRACTION_RE.sub(r"\1", starts_at.strip())
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return int(parsed.timestamp())


def _clip(value: Any, limit: int) -> str:
    return " ".join(str(value or "").split())[:limit]


def incident_id_for(alert: dict[str, Any]) -> str:
    """``ops-incident-{fingerprint}-{startsAt epoch}``; raises ValueError for unusable alerts."""
    fingerprint = str(alert.get("fingerprint") or "")
    if not fingerprint:
        labels = alert.get("labels") or {}
        canon = json.dumps(labels, sort_keys=True, separators=(",", ":"))
        fingerprint = hashlib.sha256(canon.encode("utf-8")).hexdigest()[:16]
    candidate = f"{INCIDENT_ID_PREFIX}{fingerprint}-{_epoch(str(alert.get('startsAt') or ''))}"
    if not _INCIDENT_ID_RE.fullmatch(candidate):
        raise ValueError("fingerprint contains unsupported characters")
    return candidate


def _input_for(alert: dict[str, Any], incident_id: str) -> OpsIncidentInput:
    labels = alert.get("labels") if isinstance(alert.get("labels"), dict) else {}
    annotations = alert.get("annotations") if isinstance(alert.get("annotations"), dict) else {}
    return OpsIncidentInput(
        incident_id=incident_id,
        alert_name=_clip(labels.get("alertname") or "UnknownAlert", 100),
        severity=_clip(labels.get("severity") or "unknown", 30),
        service=_clip(labels.get("service") or labels.get("job"), 64),
        starts_at=_clip(alert.get("startsAt"), 40),
        summary=_clip(annotations.get("summary"), 300),
        description=_clip(annotations.get("description"), 500),
        generator_url=_clip(alert.get("generatorURL"), 300),
    )


@router.post("/api/v1/ops/alerts", status_code=202)
async def ops_alerts_webhook(request: Request, authorization: str | None = Header(default=None)):
    expected = os.environ.get("OPS_WEBHOOK_TOKEN", "")
    if not expected:
        return _problem(503, "Ops alert webhook is not configured")
    if not webhook_authorized(authorization, expected):
        return JSONResponse({"error": "Unauthorized"}, status_code=401, headers={"WWW-Authenticate": "Bearer"})

    try:
        payload = await request.json()
    except ValueError:
        return _problem(400, "Invalid JSON body")
    alerts = payload.get("alerts") if isinstance(payload, dict) else None
    if not isinstance(alerts, list):
        return _problem(400, "alerts must be a list")

    started: list[str] = []
    skipped = 0
    for alert in alerts[:MAX_ALERTS_PER_REQUEST]:
        if not isinstance(alert, dict) or alert.get("status") != "firing":
            skipped += 1
            continue
        try:
            incident_id = incident_id_for(alert)
        except ValueError:
            logger.warning("ops webhook: skipping alert with unusable fingerprint/startsAt")
            skipped += 1
            continue
        try:
            created = await ops_client.start_ops_triage(_input_for(alert, incident_id))
        except Exception:  # noqa: BLE001
            # Non-2xx makes Alertmanager retry; ids dedupe, so the retry is safe.
            logger.exception("ops webhook: could not start triage workflow")
            return _problem(503, "Triage workflow unavailable")
        if created:
            started.append(incident_id)
        else:
            skipped += 1
    skipped += max(0, len(alerts) - MAX_ALERTS_PER_REQUEST)
    return {"started": started, "skipped": skipped}


# --- reads --------------------------------------------------------------------------------------


@router.get("/api/v1/ops/incidents")
async def list_ops_incidents(
    authorization: str | None = Header(default=None),
    limit: int = Query(default=25, ge=1, le=50),
):
    denied = _require_admin(authorization)
    if denied is not None:
        return denied
    try:
        return await ops_client.list_incidents(limit)
    except Exception:  # noqa: BLE001
        logger.exception("ops incidents list failed")
        return _problem(503, "Incident store unavailable")


@router.get("/api/v1/ops/incidents/{incident_id}")
async def get_ops_incident(incident_id: str, authorization: str | None = Header(default=None)):
    denied = _require_admin(authorization)
    if denied is not None:
        return denied
    if not _INCIDENT_ID_RE.fullmatch(incident_id):
        return _problem(404, "Incident not found")
    try:
        incident = await ops_client.get_incident(incident_id)
    except Exception:  # noqa: BLE001
        logger.exception("ops incident read failed")
        return _problem(503, "Incident store unavailable")
    if incident is None:
        return _problem(404, "Incident not found")
    return incident
