"""Dataclasses for the ops incident triage copilot (workflow ``opsIncidentTriageV1``)."""

from __future__ import annotations

from dataclasses import dataclass, field

OPS_TRIAGE_WORKFLOW = "opsIncidentTriageV1"
INCIDENT_ID_PREFIX = "ops-incident-"


@dataclass
class OpsIncidentInput:
    incident_id: str
    alert_name: str
    severity: str = "unknown"
    service: str = ""
    starts_at: str = ""
    summary: str = ""
    description: str = ""
    generator_url: str = ""


@dataclass
class OpsQueryInput:
    """Input of the read-only evidence activities. ``service`` is validated again inside them."""

    service: str = ""


@dataclass
class EvidenceItem:
    source: str  # prometheus | jaeger | loki
    title: str
    detail: str
    link: str = ""


@dataclass
class OpsEvidenceBatch:
    items: list[EvidenceItem] = field(default_factory=list)
    # Why a query was skipped or failed ("evidence unavailable" reasons).
    unavailable: list[str] = field(default_factory=list)
    # Numeric facts the deterministic fallback brief reasons over (prometheus only).
    signals: dict[str, float] = field(default_factory=dict)


@dataclass
class IncidentBrief:
    incident_id: str
    alert_name: str
    severity: str
    service: str
    starts_at: str
    summary: str
    likely_cause: str
    evidence: list[EvidenceItem]
    suggested_runbook: list[str]
    generated_at: str
