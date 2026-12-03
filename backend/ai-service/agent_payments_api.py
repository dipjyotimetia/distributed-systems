"""HTTP endpoints for mandate-bound agent payments (`/api/v1/agent/payments`, spec 1.4).

These are plain FastAPI routes rather than ai_contract/ generated ones: ai_contract/ is produced by
openapi-generator and its router only returns 500 "Not implemented" unless a BaseAiApi subclass
exists, so hand-written routes in a separate module keep the generated package untouched.
The paths are documented in contracts/openapi/ai.yaml (tag `agent-payments`).

Ownership: a workflow whose id does not start with `agent-pay-u{callerId}-` is a 404, never a 403.
"""

from __future__ import annotations

import asyncio
import logging
from typing import Any

from fastapi import APIRouter, Header
from fastapi.responses import JSONResponse
from temporalio.client import WorkflowHandle
from temporalio.service import RPCError, RPCStatusCode

from caller_identity import bearer_token, user_id_from_authorization
from temporal import client as temporal_client
from temporal.mandate_tools import MandateHttpError, request_confirmation
from temporal.payment_rules import (
    AWAITING_CONFIRMATION,
    CONFIRM_SIGNAL,
    PAYMENT_WORKFLOW,
    REJECT_SIGNAL,
    STATUS_QUERY,
    owns_payment,
    payment_id_prefix,
    payments_enabled,
)

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/api/v1/agent/payments", tags=["agent-payments"])

_LIST_LIMIT = 50


def _problem(status: int, code: str, detail: str) -> JSONResponse:
    return JSONResponse(
        status_code=status,
        content={"title": code, "status": status, "code": code, "detail": detail},
        media_type="application/problem+json",
    )


def _caller(authorization: str | None) -> tuple[str | None, JSONResponse | None]:
    """(user_id, None) or (None, error response). 503 when disabled, 401 when unidentified."""
    if not payments_enabled():
        return None, _problem(503, "AGENT_PAYMENTS_DISABLED", "Agent payments are disabled")
    user_id = user_id_from_authorization(authorization)
    if user_id is None:
        return None, _problem(401, "UNAUTHENTICATED", "A valid bearer token is required")
    return user_id, None


async def _status_of(handle: WorkflowHandle) -> dict[str, Any]:
    return await handle.query(STATUS_QUERY, result_type=dict)


def _is_not_found(exc: BaseException) -> bool:
    return isinstance(exc, RPCError) and exc.status == RPCStatusCode.NOT_FOUND


@router.get("")
async def list_payments(authorization: str | None = Header(default=None)):
    user_id, error = _caller(authorization)
    if error:
        return error
    try:
        client = await temporal_client.get_client()
        query = f'WorkflowType = "{PAYMENT_WORKFLOW}" AND WorkflowId STARTS_WITH "{payment_id_prefix(user_id)}"'
        rows = []
        async for execution in client.list_workflows(query, limit=_LIST_LIMIT):
            rows.append(execution)

        async def load(execution) -> tuple[bool, Any, dict[str, Any] | None]:
            running = execution.status is not None and execution.status.name == "RUNNING"
            try:
                handle = client.get_workflow_handle(execution.id)
                return running, execution.start_time, await _status_of(handle)
            except Exception:  # noqa: BLE001 - one broken row must not hide the others
                logger.warning("agent payment status unavailable id=%s", execution.id, exc_info=True)
                return running, execution.start_time, None

        loaded = await asyncio.gather(*(load(e) for e in rows))
    except Exception as exc:  # noqa: BLE001
        logger.exception("agent payments list failed")
        return _problem(503, "WORKFLOW_UNAVAILABLE", f"Agent workflow unavailable: {exc}")
    # Running first, then newest first.
    loaded.sort(key=lambda item: item[1].timestamp() if item[1] else 0.0, reverse=True)
    loaded.sort(key=lambda item: not item[0])
    return [status for _, _, status in loaded if status is not None]


async def _handle_for(authorization: str | None, workflow_id: str):
    user_id, error = _caller(authorization)
    if error:
        return None, None, error
    if not owns_payment(user_id, workflow_id):
        return None, None, _problem(404, "PAYMENT_NOT_FOUND", "Agent payment not found")
    try:
        client = await temporal_client.get_client()
    except Exception as exc:  # noqa: BLE001
        logger.exception("temporal unavailable")
        return None, None, _problem(503, "WORKFLOW_UNAVAILABLE", f"Agent workflow unavailable: {exc}")
    return user_id, client.get_workflow_handle(workflow_id), None


@router.get("/{workflow_id}")
async def get_payment(workflow_id: str, authorization: str | None = Header(default=None)):
    _, handle, error = await _handle_for(authorization, workflow_id)
    if error:
        return error
    try:
        return await _status_of(handle)
    except Exception as exc:  # noqa: BLE001
        if _is_not_found(exc):
            return _problem(404, "PAYMENT_NOT_FOUND", "Agent payment not found")
        logger.exception("agent payment status failed")
        return _problem(503, "WORKFLOW_UNAVAILABLE", f"Agent workflow unavailable: {exc}")


@router.post("/{workflow_id}/confirm", status_code=202)
async def confirm_payment(workflow_id: str, authorization: str | None = Header(default=None)):
    _, handle, error = await _handle_for(authorization, workflow_id)
    if error:
        return error
    try:
        state = await _status_of(handle)
    except Exception as exc:  # noqa: BLE001
        if _is_not_found(exc):
            return _problem(404, "PAYMENT_NOT_FOUND", "Agent payment not found")
        return _problem(503, "WORKFLOW_UNAVAILABLE", f"Agent workflow unavailable: {exc}")
    if state.get("status") != AWAITING_CONFIRMATION:
        return _problem(409, "NOT_AWAITING_CONFIRMATION", "The payment is not awaiting confirmation")

    token = bearer_token(authorization)
    try:
        confirmation = await request_confirmation(
            str(state["mandateId"]), token, int(state["toAccountId"]), str(state["amount"]), workflow_id
        )
    except MandateHttpError as exc:
        return _problem(exc.status, exc.code, str(exc))
    try:
        await handle.signal(
            CONFIRM_SIGNAL,
            {"confirmationToken": confirmation["confirmationToken"], "authToken": token},
        )
    except Exception as exc:  # noqa: BLE001
        logger.exception("confirm signal failed")
        return _problem(409, "NOT_AWAITING_CONFIRMATION", f"Could not deliver confirmation: {exc}")
    return JSONResponse(status_code=202, content=await _status_of(handle))


@router.post("/{workflow_id}/reject", status_code=202)
async def reject_payment(workflow_id: str, authorization: str | None = Header(default=None)):
    _, handle, error = await _handle_for(authorization, workflow_id)
    if error:
        return error
    try:
        state = await _status_of(handle)
    except Exception as exc:  # noqa: BLE001
        if _is_not_found(exc):
            return _problem(404, "PAYMENT_NOT_FOUND", "Agent payment not found")
        return _problem(503, "WORKFLOW_UNAVAILABLE", f"Agent workflow unavailable: {exc}")
    if state.get("status") != AWAITING_CONFIRMATION:
        return _problem(409, "NOT_AWAITING_CONFIRMATION", "The payment is not awaiting confirmation")
    try:
        await handle.signal(REJECT_SIGNAL, {})
    except Exception as exc:  # noqa: BLE001
        return _problem(409, "NOT_AWAITING_CONFIRMATION", f"Could not deliver rejection: {exc}")
    return JSONResponse(status_code=202, content=await _status_of(handle))
