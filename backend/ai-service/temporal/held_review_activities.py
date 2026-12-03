"""Activities that talk to transactions-service for the held-transfer review."""

from __future__ import annotations

import os
from typing import Any

import httpx
from temporalio import activity
from temporalio.exceptions import ApplicationError

from temporal.reviewer_token import ReviewerTokenError, mint_reviewer_token

NOT_HELD = "NOT_HELD"


def _base_url() -> str:
    return os.environ.get("TRANSACTIONS_SERVICE_URL", "http://transactions-service:8080").rstrip("/")


def _headers() -> dict[str, str]:
    try:
        token = mint_reviewer_token()
    except ReviewerTokenError as exc:
        raise ApplicationError(str(exc), non_retryable=True) from exc
    return {"Authorization": f"Bearer {token}"}


def _problem_code(resp: httpx.Response) -> str:
    try:
        body = resp.json()
        if isinstance(body, dict):
            return str(body.get("code") or "")
    except ValueError:
        pass
    return ""


@activity.defn(name="getHeldReviewContext")
async def get_held_review_context(transaction_id: int) -> dict[str, Any]:
    url = f"{_base_url()}/api/v1/transactions/admin/{int(transaction_id)}/review-context"
    async with httpx.AsyncClient(timeout=10.0) as client:
        resp = await client.get(url, headers=_headers())
    if 400 <= resp.status_code < 500:
        raise ApplicationError(
            f"review-context returned {resp.status_code}", non_retryable=True
        )
    resp.raise_for_status()
    return resp.json()


@activity.defn(name="saveHeldAiReview")
async def save_held_ai_review(payload: dict[str, Any]) -> dict[str, Any]:
    """PUT the advisory review. Returns ``{"saved": False, "reason": "NOT_HELD"}`` on 409 NOT_HELD."""
    txn_id = int(payload["transaction_id"])
    url = f"{_base_url()}/api/v1/transactions/admin/{txn_id}/ai-review"
    async with httpx.AsyncClient(timeout=10.0) as client:
        resp = await client.put(url, json=payload["review"], headers=_headers())
    if resp.status_code == 409 and _problem_code(resp) == NOT_HELD:
        return {"saved": False, "reason": NOT_HELD}
    if 400 <= resp.status_code < 500:
        raise ApplicationError(f"ai-review returned {resp.status_code}", non_retryable=True)
    resp.raise_for_status()
    return {"saved": True, "reason": ""}
