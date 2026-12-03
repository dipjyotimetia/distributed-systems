"""Activities and HTTP helpers that talk to transactions-service about agent mandates.

The customer's bearer token is forwarded as-is; transactions-service enforces ownership and the
mandate rules. A 4xx from it is a final answer (non-retryable, carrying the problem `code`);
5xx and connection errors are retried by Temporal (safe for payments thanks to Idempotency-Key).
"""

from __future__ import annotations

import json
import os
from typing import Any

import httpx
from temporalio import activity
from temporalio.exceptions import ApplicationError

from temporal.models import ToolResult
from temporal.payment_rules import (
    LIST_MANDATES_TOOL,
    confirm_timeout_seconds,
    payments_enabled,
)

MANDATE_ERROR_TYPE = "MandateHttpError"
_TIMEOUT = httpx.Timeout(15.0)
# 408/429 are transient even though they are 4xx.
_RETRYABLE_4XX = {408, 425, 429}


def _base_url() -> str:
    url = os.environ.get("TRANSACTIONS_SERVICE_URL", "http://transactions-service:8080").rstrip("/")
    return f"{url}/api/v1/transactions/mandates"


def _headers(token: str, extra: dict[str, str] | None = None) -> dict[str, str]:
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if extra:
        headers.update(extra)
    return headers


class MandateHttpError(Exception):
    """Non-2xx answer from transactions-service (used by the HTTP endpoints)."""

    def __init__(self, status: int, code: str, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.code = code


def _problem(resp: httpx.Response) -> tuple[str, str]:
    code = ""
    message = f"transactions-service returned {resp.status_code}"
    try:
        body = resp.json()
        if isinstance(body, dict):
            code = str(body.get("code") or "")
            message = str(body.get("detail") or body.get("title") or message)
    except ValueError:
        pass
    return code or f"HTTP_{resp.status_code}", message


def _raise_for_activity(resp: httpx.Response) -> None:
    if resp.is_success:
        return
    code, message = _problem(resp)
    non_retryable = 400 <= resp.status_code < 500 and resp.status_code not in _RETRYABLE_4XX
    # details = (code, http status) so the workflow can use the code as the refusal reason.
    raise ApplicationError(
        f"{code}: {message}",
        code,
        resp.status_code,
        type=MANDATE_ERROR_TYPE,
        non_retryable=non_retryable,
    )


@activity.defn(name="getMandate")
async def get_mandate(payload: dict[str, Any]) -> dict[str, Any]:
    mandate_id = str(payload.get("mandate_id") or "")
    async with httpx.AsyncClient(timeout=_TIMEOUT) as client:
        resp = await client.get(
            f"{_base_url()}/{mandate_id}", headers=_headers(str(payload.get("auth_token") or ""))
        )
    _raise_for_activity(resp)
    return resp.json()


@activity.defn(name="listMandates")
async def list_mandates(payload: dict[str, Any]) -> list[dict[str, Any]]:
    async with httpx.AsyncClient(timeout=_TIMEOUT) as client:
        resp = await client.get(_base_url(), headers=_headers(str(payload.get("auth_token") or "")))
    _raise_for_activity(resp)
    return resp.json()


@activity.defn(name="executeMandatePayment")
async def execute_mandate_payment(payload: dict[str, Any]) -> dict[str, Any]:
    """POST /mandates/{id}/payments with a stable Idempotency-Key (agentpay:{workflowId})."""
    mandate_id = str(payload.get("mandate_id") or "")
    body = payload.get("body") or {}
    async with httpx.AsyncClient(timeout=_TIMEOUT) as client:
        resp = await client.post(
            f"{_base_url()}/{mandate_id}/payments",
            headers=_headers(
                str(payload.get("auth_token") or ""),
                {"Idempotency-Key": str(payload.get("idempotency_key") or ""), "Content-Type": "application/json"},
            ),
            json=body,
        )
    _raise_for_activity(resp)
    return resp.json()


@activity.defn(name="paymentSettings")
async def payment_settings() -> dict[str, Any]:
    """Worker-side configuration, read in an activity so workflow code stays deterministic."""
    return {"enabled": payments_enabled(), "confirmTimeoutSeconds": confirm_timeout_seconds()}


async def list_mandates_tool(auth_token: str) -> ToolResult:
    """`list_mandates` agent tool (read-only)."""
    try:
        async with httpx.AsyncClient(timeout=_TIMEOUT) as client:
            resp = await client.get(_base_url(), headers=_headers(auth_token))
    except httpx.HTTPError as exc:
        raise ApplicationError(f"transactions-service unreachable: {exc}") from exc
    if resp.is_success:
        return ToolResult(name=LIST_MANDATES_TOOL, call_id="", content=json.dumps(resp.json()))
    code, message = _problem(resp)
    if resp.status_code >= 500:
        raise ApplicationError(f"{code}: {message}")
    return ToolResult(name=LIST_MANDATES_TOOL, call_id="", content="", error=f"{code}: {message}")


async def request_confirmation(
    mandate_id: str, auth_token: str, to_account_id: int, amount: str, agent_run_id: str
) -> dict[str, Any]:
    """POST /mandates/{id}/confirmations with the caller's JWT. Raises MandateHttpError on non-2xx."""
    try:
        async with httpx.AsyncClient(timeout=_TIMEOUT) as client:
            resp = await client.post(
                f"{_base_url()}/{mandate_id}/confirmations",
                headers=_headers(auth_token, {"Content-Type": "application/json"}),
                json={"toAccountId": to_account_id, "amount": amount, "agentRunId": agent_run_id},
            )
    except httpx.HTTPError as exc:
        raise MandateHttpError(503, "UPSTREAM_UNAVAILABLE", str(exc)) from exc
    if not resp.is_success:
        code, message = _problem(resp)
        raise MandateHttpError(resp.status_code, code, message)
    return resp.json()
