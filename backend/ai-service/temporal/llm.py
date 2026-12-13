"""Durable LiteLLM activity with fixture mode and HTTP retry hints."""

from __future__ import annotations

import json
import os
import re
import time
from datetime import timedelta
from typing import Any

from temporalio import activity
from temporalio.common import RetryPolicy
from temporalio.exceptions import ApplicationError

from temporal.models import LlmMessage, LlmRequest, LlmResponse

PROVIDER_MODELS = {
    "anthropic": "anthropic/claude-sonnet-5-5",
    "openai": "openai/gpt-4o-mini",
    "gemini": "gemini/gemini-2.0-flash",
    "xai": "xai/grok-3-mini",
    "openrouter": "openrouter/mistralai/mistral-small-3.2-24b-instruct",
}

READ_ONLY_TOOLS = [
    {
        "type": "function",
        "function": {
            "name": "get_balance",
            "description": "Get the balance for an account owned by the caller.",
            "parameters": {
                "type": "object",
                "properties": {
                    "account_id": {"type": "string", "description": "Account id"},
                },
                "required": ["account_id"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "list_transactions",
            "description": "List recent transactions for the caller.",
            "parameters": {
                "type": "object",
                "properties": {
                    "account_id": {"type": "string"},
                    "limit": {"type": "integer", "default": 10},
                },
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "get_kyc_status",
            "description": "Get the caller's KYC case status.",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    {
        "type": "function",
        "function": {
            "name": "get_dispute_status",
            "description": "Get dispute status by case id for the caller.",
            "parameters": {
                "type": "object",
                "properties": {
                    "case_id": {"type": "integer"},
                },
                "required": ["case_id"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "search_knowledge",
            "description": "Search bank policy and owned documents (RAG). Use for dispute timeframes, KYC checklists, and evidence.",
            "parameters": {
                "type": "object",
                "properties": {
                    "query": {"type": "string"},
                    "doc_type": {
                        "type": "string",
                        "enum": ["POLICY", "KYC_EVIDENCE", "DISPUTE_EVIDENCE", "STATEMENT", "OTHER"],
                    },
                    "limit": {"type": "integer", "default": 5},
                },
                "required": ["query"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "get_document_excerpt",
            "description": "Fetch a citable excerpt for a knowledge document id returned by search_knowledge.",
            "parameters": {
                "type": "object",
                "properties": {
                    "document_id": {"type": "string"},
                    "max_chars": {"type": "integer", "default": 1200},
                },
                "required": ["document_id"],
            },
        },
    },
]


DEFAULT_PROVIDER = "openai"


def resolve_target(req: LlmRequest) -> tuple[str, str]:
    """(provider, model) for a request.

    Workflows leave provider/model empty so the choice is worker config, not workflow code:
    AI_LLM_PROVIDER picks the provider (default openai) and AI_LLM_MODEL overrides its model.
    """
    provider = req.provider or os.environ.get("AI_LLM_PROVIDER", "").strip() or DEFAULT_PROVIDER
    if provider not in PROVIDER_MODELS:
        raise ApplicationError(
            f"Unknown LLM provider {provider!r}; expected one of {sorted(PROVIDER_MODELS)}",
            non_retryable=True,
        )
    model = req.model or os.environ.get("AI_LLM_MODEL", "").strip() or PROVIDER_MODELS[provider]
    return provider, model


def resolve_max_tokens(req: LlmRequest) -> int:
    """AI_LLM_MAX_TOKENS, when set, replaces the per-call ceiling (e.g. for a model that thinks longer)."""
    raw = os.environ.get("AI_LLM_MAX_TOKENS", "").strip()
    if raw:
        try:
            value = int(raw)
        except ValueError as exc:
            raise ApplicationError(f"AI_LLM_MAX_TOKENS must be an integer, got {raw!r}", non_retryable=True) from exc
        if value > 0:
            return value
    return req.max_tokens


def llm_retry_policy(retry_after_seconds: float | None = None) -> RetryPolicy:
    """Build a Temporal retry policy, optionally from HTTP Retry-After."""
    initial = timedelta(seconds=max(1.0, retry_after_seconds or 1.0))
    return RetryPolicy(
        initial_interval=initial,
        backoff_coefficient=2.0,
        maximum_interval=timedelta(seconds=60),
        maximum_attempts=5,
    )


_PAY_MANDATE_RE = re.compile(r"mandate\s+([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})")
_PAY_TO_RE = re.compile(r"\bto\s+(?:account\s+)?(\d+)\b", re.I)
_PAY_AMOUNT_RE = re.compile(r"(\d+(?:\.\d{1,4})?)\s*([A-Za-z]{3})\b")


def _fixture_payment_args(message: str) -> dict[str, Any] | None:
    """`pay 25.00 USD to 202 using mandate <uuid>` -> propose_payment args (fixture mode only)."""
    from temporal.payment_rules import payments_enabled

    if not payments_enabled() or not re.search(r"\bpay\b", message, re.I):
        return None
    mandate, to, amount = _PAY_MANDATE_RE.search(message), _PAY_TO_RE.search(message), _PAY_AMOUNT_RE.search(message)
    if not (mandate and to and amount):
        return None
    return {
        "mandate_id": mandate.group(1).lower(),
        "to_account_id": int(to.group(1)),
        "amount": amount.group(1),
        "currency": amount.group(2).upper(),
        "description": "Fixture agent payment",
    }


_LEGACY_TOOL_RESULT = re.compile(r"^Tool (\w+) result: ")


def _pending_tool_result(messages: list[LlmMessage]) -> tuple[str, str] | None:
    """(tool name, output) when the conversation ends with a tool result, else None.

    Handles role="tool" messages and the legacy role="user" "Tool X result: ..." form that
    histories recorded before the tool-role patch still produce.
    """
    if not messages:
        return None
    last = messages[-1]
    if last.role == "tool":
        return last.name or "", last.content
    if last.role == "user":
        match = _LEGACY_TOOL_RESULT.match(last.content)
        if match:
            return match.group(1), last.content[match.end():]
    return None


def _fixture_reply(req: LlmRequest) -> LlmResponse:
    last_user = next((m.content for m in reversed(req.messages) if m.role == "user"), "")
    provider, model = resolve_target(req)

    # Structured research fixtures return JSON the workflows can parse.
    if req.response_format and "json_schema" in (req.response_format or {}):
        schema_name = req.response_format.get("json_schema", {}).get("name", "")
        if schema_name == "dispute_draft":
            content = json.dumps(
                {
                    "reason_code": "UNAUTHORIZED",
                    "summary": f"Fixture draft for: {last_user[:120]}",
                    "recommended_action": "REQUEST_EVIDENCE",
                    "confidence": 0.82,
                    "evidence_notes": "Fixture evidence summary",
                    "ledger_notes": "Fixture ledger summary",
                    "policy_notes": "Fixture policy summary",
                    "problems": [],
                }
            )
        elif schema_name == "held_review_summary":
            fields = {
                line.split(": ", 1)[0]: line.split(": ", 1)[1]
                for line in last_user.splitlines()
                if ": " in line and not line.startswith("-")
            }
            content = json.dumps(
                {
                    "summary": (
                        f"Fixture held-transfer review: {fields.get('Risk level', 'UNKNOWN')} risk, "
                        f"indicators {fields.get('Indicators', 'NONE')}, "
                        f"suggested action {fields.get('Recommendation', 'ESCALATE')}."
                    ),
                    "problems": [],
                }
            )
        elif schema_name == "agent_tool_plan":
            content = json.dumps(
                {
                    "reply": f"Fixture agent reply for: {last_user[:120]}",
                    "tool_calls": [],
                }
            )
        else:
            content = json.dumps({"summary": f"Fixture structured reply: {last_user[:80]}"})
        return LlmResponse(content=content, provider=provider, model=model, duration_ms=1)

    # A tool result ends the fixture turn: answer from it instead of planning the same tool again
    # (the original question still mentions "balance", which would loop until max_turns).
    pending = _pending_tool_result(req.messages)
    if pending is not None:
        tool_name, output = pending
        if tool_name == "propose_payment":
            content = "I submitted your payment proposal. You can follow its status in the app."
        else:
            content = f"Fixture banking agent answer from {tool_name or 'tool'}: {output[:300]}"
        return LlmResponse(content=content, provider=provider, model=model, duration_ms=1)

    # The caller asked for an answer without tools (the agent's last turn).
    if req.tool_choice == "none":
        return LlmResponse(
            content=f"Fixture banking agent reply: {last_user[:200]}",
            provider=provider,
            model=model,
            duration_ms=1,
        )

    # Simple heuristic tool plan in fixture mode so agent loops are exercisable.
    lowered = last_user.lower()
    tool_calls: list[dict[str, Any]] = []
    payment_args = _fixture_payment_args(last_user)
    if payment_args is not None:
        tool_calls.append(
            {
                "id": "call_fixture_pay",
                "type": "function",
                "function": {"name": "propose_payment", "arguments": json.dumps(payment_args)},
            }
        )
        content = ""
    elif "balance" in lowered and "account" in lowered:
        # Prefer explicit account id if present as digits after "account".
        tool_calls.append(
            {
                "id": "call_fixture_balance",
                "type": "function",
                "function": {
                    "name": "get_balance",
                    "arguments": json.dumps({"account_id": "1"}),
                },
            }
        )
        content = ""
    elif "transaction" in lowered:
        tool_calls.append(
            {
                "id": "call_fixture_txns",
                "type": "function",
                "function": {
                    "name": "list_transactions",
                    "arguments": json.dumps({"limit": 5}),
                },
            }
        )
        content = ""
    elif "kyc" in lowered:
        tool_calls.append(
            {
                "id": "call_fixture_kyc",
                "type": "function",
                "function": {"name": "get_kyc_status", "arguments": "{}"},
            }
        )
        content = ""
    elif "dispute" in lowered and "timeframe" not in lowered and "policy" not in lowered:
        tool_calls.append(
            {
                "id": "call_fixture_dispute",
                "type": "function",
                "function": {
                    "name": "get_dispute_status",
                    "arguments": json.dumps({"case_id": 1}),
                },
            }
        )
        content = ""
    elif any(word in lowered for word in ("policy", "timeframe", "kyc document", "knowledge")):
        tool_calls.append(
            {
                "id": "call_fixture_knowledge",
                "type": "function",
                "function": {
                    "name": "search_knowledge",
                    "arguments": json.dumps({"query": last_user[:200], "doc_type": "POLICY", "limit": 3}),
                },
            }
        )
        content = ""
    else:
        content = f"Fixture banking agent reply: {last_user[:200]}"

    return LlmResponse(
        content=content,
        provider=provider,
        model=model,
        tool_calls=tool_calls,
        duration_ms=1,
    )


def _extract_retry_after(headers: dict[str, str] | None) -> float | None:
    if not headers:
        return None
    raw = headers.get("retry-after") or headers.get("Retry-After")
    if not raw:
        return None
    try:
        return float(raw)
    except ValueError:
        return None


@activity.defn(name="llmComplete")
async def llm_complete(req: LlmRequest) -> LlmResponse:
    """Call an LLM via LiteLLM (or fixture mode). Retries honor Retry-After."""
    start = time.monotonic()
    if os.environ.get("AI_PROVIDER_MODE", "live") == "fixture":
        return _fixture_reply(req)

    try:
        import litellm
    except ImportError as exc:  # pragma: no cover - dependency present in image
        raise ApplicationError("litellm is not installed", non_retryable=True) from exc

    provider, model = resolve_target(req)
    messages = [_provider_message(m) for m in req.messages]
    kwargs: dict[str, Any] = {
        "model": model,
        "messages": messages,
        "max_tokens": resolve_max_tokens(req),
    }
    if req.response_format:
        kwargs["response_format"] = req.response_format
    else:
        from temporal.payment_rules import PAYMENT_TOOL_SCHEMAS, payments_enabled

        kwargs["tools"] = READ_ONLY_TOOLS + (PAYMENT_TOOL_SCHEMAS if payments_enabled() else [])
        kwargs["tool_choice"] = req.tool_choice or "auto"

    try:
        response = await litellm.acompletion(**kwargs)
    except Exception as exc:
        retry_after = None
        status = getattr(exc, "status_code", None)
        headers = getattr(exc, "headers", None) or getattr(exc, "response", None)
        if headers is not None and hasattr(headers, "headers"):
            retry_after = _extract_retry_after(dict(headers.headers))
        elif isinstance(headers, dict):
            retry_after = _extract_retry_after(headers)
        non_retryable = status in {400, 401, 403, 404} if status else False
        raise ApplicationError(
            f"LLM call failed: {exc}",
            non_retryable=non_retryable,
        ) from exc

    choice = response.choices[0]
    message = choice.message
    tool_calls: list[dict[str, Any]] = []
    raw_tools = getattr(message, "tool_calls", None) or []
    for call in raw_tools:
        tool_calls.append(
            {
                "id": getattr(call, "id", "") or "",
                "type": "function",
                "function": {
                    "name": call.function.name,
                    "arguments": call.function.arguments or "{}",
                },
            }
        )

    return LlmResponse(
        content=message.content or "",
        provider=provider,
        model=model,
        tool_calls=tool_calls,
        duration_ms=int((time.monotonic() - start) * 1000),
    )


def _provider_message(m: LlmMessage) -> dict[str, Any]:
    """OpenAI-format message for LiteLLM (it maps tool roles for the other providers)."""
    out: dict[str, Any] = {"role": m.role, "content": m.content}
    if m.role == "tool":
        out["tool_call_id"] = m.tool_call_id or ""
        if m.name:
            out["name"] = m.name
    elif m.role == "assistant" and m.tool_calls:
        out["tool_calls"] = m.tool_calls
        out["content"] = m.content or None
    return out
