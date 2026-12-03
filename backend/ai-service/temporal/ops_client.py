"""Temporal client helpers for the ops incident triage copilot (used by the FastAPI process)."""

from __future__ import annotations

import asyncio
import dataclasses
from datetime import timedelta
from typing import Any

from temporalio.client import WorkflowExecutionStatus
from temporalio.common import WorkflowIDReusePolicy
from temporalio.exceptions import WorkflowAlreadyStartedError
from temporalio.service import RPCError, RPCStatusCode

from temporal import TASK_QUEUE
from temporal.client import get_client
from temporal.ops_models import INCIDENT_ID_PREFIX, OPS_TRIAGE_WORKFLOW, IncidentBrief, OpsIncidentInput

_RESULT_FETCH_TIMEOUT = 5.0


async def start_ops_triage(inp: OpsIncidentInput) -> bool:
    """Start the triage workflow. Returns False when this incident id already exists.

    REJECT_DUPLICATE keeps a re-sent webhook (Alertmanager repeat/retry) from re-running a
    finished triage for as long as Temporal retains the closed execution.
    """
    client = await get_client()
    try:
        await client.start_workflow(
            OPS_TRIAGE_WORKFLOW,
            inp,
            id=inp.incident_id,
            task_queue=TASK_QUEUE,
            id_reuse_policy=WorkflowIDReusePolicy.REJECT_DUPLICATE,
            execution_timeout=timedelta(minutes=10),
            memo={"alertName": inp.alert_name, "severity": inp.severity, "service": inp.service},
        )
    except WorkflowAlreadyStartedError:
        return False
    return True


def brief_to_json(brief: IncidentBrief) -> dict[str, Any]:
    return {
        "incidentId": brief.incident_id,
        "alertName": brief.alert_name,
        "severity": brief.severity,
        "service": brief.service,
        "startsAt": brief.starts_at,
        "summary": brief.summary,
        "likelyCause": brief.likely_cause,
        "evidence": [dataclasses.asdict(e) for e in brief.evidence],
        "suggestedRunbook": list(brief.suggested_runbook),
        "generatedAt": brief.generated_at,
    }


def _status_name(status: WorkflowExecutionStatus | None) -> str:
    return status.name if status is not None else "UNKNOWN"


async def _brief_for(handle: Any) -> dict[str, Any] | None:
    try:
        brief = await asyncio.wait_for(handle.result(result_type=IncidentBrief), _RESULT_FETCH_TIMEOUT)
    except Exception:  # noqa: BLE001 - unreadable result degrades to "no brief"
        return None
    return brief_to_json(brief)


async def list_incidents(limit: int) -> list[dict[str, Any]]:
    client = await get_client()
    query = f'WorkflowType="{OPS_TRIAGE_WORKFLOW}"'
    executions = []
    async for ex in client.list_workflows(query, limit=limit):
        executions.append(ex)

    async def _one(ex: Any) -> dict[str, Any]:
        memo = {}
        try:
            memo = dict(await ex.memo())
        except Exception:  # noqa: BLE001
            pass
        brief = None
        if ex.status == WorkflowExecutionStatus.COMPLETED:
            brief = await _brief_for(client.get_workflow_handle(ex.id, run_id=ex.run_id))
        return {
            "incidentId": ex.id,
            "status": _status_name(ex.status),
            "startedAt": ex.start_time.isoformat() if ex.start_time else None,
            "alertName": (brief or {}).get("alertName") or memo.get("alertName"),
            "severity": (brief or {}).get("severity") or memo.get("severity"),
            "service": (brief or {}).get("service") or memo.get("service"),
            "brief": brief,
        }

    return list(await asyncio.gather(*[_one(ex) for ex in executions]))


async def get_incident(incident_id: str) -> dict[str, Any] | None:
    """The incident with its brief once finished, or None when no triage workflow has this id."""
    if not incident_id.startswith(INCIDENT_ID_PREFIX):
        return None
    client = await get_client()
    handle = client.get_workflow_handle(incident_id)
    try:
        desc = await handle.describe()
    except RPCError as exc:
        if exc.status == RPCStatusCode.NOT_FOUND:
            return None
        raise
    if desc.workflow_type != OPS_TRIAGE_WORKFLOW:
        return None
    memo = {}
    try:
        memo = dict(await desc.memo())
    except Exception:  # noqa: BLE001
        pass
    brief = None
    if desc.status == WorkflowExecutionStatus.COMPLETED:
        brief = await _brief_for(handle)
    return {
        "incidentId": incident_id,
        "status": _status_name(desc.status),
        "startedAt": desc.start_time.isoformat() if desc.start_time else None,
        "alertName": (brief or {}).get("alertName") or memo.get("alertName"),
        "severity": (brief or {}).get("severity") or memo.get("severity"),
        "service": (brief or {}).get("service") or memo.get("service"),
        "brief": brief,
    }
