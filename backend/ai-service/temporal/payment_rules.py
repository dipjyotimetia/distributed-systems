"""Pure helpers for mandate-bound agent payments (spec docs/specs/ai-agents/design.md, 1.4).

Nothing here does I/O, so it is safe to import from workflow code. The environment is only read
from activities, guardrails and HTTP handlers (never from workflow code).
"""

from __future__ import annotations

import os
import re
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
from typing import Any

PAYMENT_WORKFLOW = "agentPaymentV1"
CONFIRM_SIGNAL = "confirmPaymentV1"
REJECT_SIGNAL = "rejectPaymentV1"
STATUS_QUERY = "status"
PAYMENT_ID_PREFIX = "agent-pay-u"

LIST_MANDATES_TOOL = "list_mandates"
PROPOSE_PAYMENT_TOOL = "propose_payment"
PAYMENT_TOOLS = frozenset({LIST_MANDATES_TOOL, PROPOSE_PAYMENT_TOOL})

# Workflow statuses (AgentPaymentStatus.status).
SUBMITTED = "SUBMITTED"
CHECKING = "CHECKING"
AWAITING_CONFIRMATION = "AWAITING_CONFIRMATION"
EXECUTING = "EXECUTING"
EXECUTED = "EXECUTED"
HELD = "HELD"
REFUSED = "REFUSED"
REJECTED_BY_CUSTOMER = "REJECTED_BY_CUSTOMER"
EXPIRED = "EXPIRED"
FAILED = "FAILED"

DEFAULT_CONFIRM_TIMEOUT_SECONDS = 900

_AMOUNT_RE = re.compile(r"^\d{1,15}(\.\d{1,4})?$")
_CURRENCY_RE = re.compile(r"^[A-Z]{3}$")
_PROPOSE_KEYS = {"mandate_id", "to_account_id", "amount", "currency", "description"}


def payments_enabled() -> bool:
    return os.environ.get("AGENT_PAYMENTS_ENABLED", "true").strip().lower() not in {"false", "0", "no", "off"}


def confirm_timeout_seconds() -> int:
    raw = os.environ.get("AGENT_PAYMENT_CONFIRM_TIMEOUT_SECONDS", "")
    try:
        value = int(raw)
    except ValueError:
        return DEFAULT_CONFIRM_TIMEOUT_SECONDS
    return value if value > 0 else DEFAULT_CONFIRM_TIMEOUT_SECONDS


def payment_id_prefix(user_id: str | int) -> str:
    return f"{PAYMENT_ID_PREFIX}{user_id}-"


def owns_payment(user_id: str | int, workflow_id: str) -> bool:
    return workflow_id.startswith(payment_id_prefix(user_id))


def parse_amount(value: Any) -> Decimal | None:
    """Positive decimal with at most 4 fractional digits, from a str or int. None when invalid."""
    if isinstance(value, bool) or not isinstance(value, (str, int)):
        return None
    text = str(value).strip()
    if not _AMOUNT_RE.match(text):
        return None
    try:
        amount = Decimal(text)
    except InvalidOperation:
        return None
    return amount if amount > 0 else None


def _parse_account_id(value: Any) -> int | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if value > 0 else None
    if isinstance(value, str) and value.isascii() and value.isdigit() and len(value) <= 18:
        number = int(value)
        return number if number > 0 else None
    return None


def parse_account_id(value: Any) -> int | None:
    return _parse_account_id(value)


def validate_propose_payment_args(args: dict[str, Any]) -> str | None:
    """Argument validation for propose_payment. Returns a refusal reason, or None when valid."""
    unknown = set(args) - _PROPOSE_KEYS
    if unknown:
        return f"unexpected arguments: {', '.join(sorted(unknown))}"
    mandate_id = args.get("mandate_id")
    try:
        if not isinstance(mandate_id, str):
            raise ValueError
        uuid.UUID(mandate_id)
    except ValueError:
        return "mandate_id must be a UUID"
    if _parse_account_id(args.get("to_account_id")) is None:
        return "to_account_id must be a positive integer"
    if parse_amount(args.get("amount")) is None:
        return "amount must be a positive decimal string with at most 4 decimals"
    currency = args.get("currency")
    if not isinstance(currency, str) or not _CURRENCY_RE.match(currency):
        return "currency must be a 3-letter uppercase ISO code"
    description = args.get("description")
    if description is not None:
        if not isinstance(description, str) or len(description) > 200:
            return "description must be a string of at most 200 characters"
        lowered = description.lower()
        if any(token in lowered for token in ("password", "cvv")) or any(
            ord(ch) < 32 for ch in description
        ):
            return "description contains forbidden content"
    return None


def normalize_amount(amount: Decimal) -> str:
    return format(amount, "f")


@dataclass
class PreCheckOutcome:
    ok: bool
    code: str | None = None
    reason: str | None = None
    details: dict[str, Any] = field(default_factory=dict)


def precheck_mandate(
    mandate: dict[str, Any],
    *,
    to_account_id: int,
    amount: Decimal,
    currency: str,
    now: datetime,
) -> PreCheckOutcome:
    """Mirror of the server rules in spec 1.2 (minus signature/step-up). The server re-checks all."""

    def refuse(code: str, reason: str) -> PreCheckOutcome:
        return PreCheckOutcome(ok=False, code=code, reason=reason)

    status = str(mandate.get("status") or "")
    valid_until = _parse_instant(mandate.get("validUntil"))
    if status == "EXPIRED" or (valid_until is not None and valid_until <= now):
        return refuse("MANDATE_EXPIRED", "The mandate has expired")
    if status != "ACTIVE":
        return refuse("MANDATE_INACTIVE", f"The mandate is {status.lower() or 'not active'}")
    payees = {int(p) for p in mandate.get("payeeAccountIds") or []}
    if to_account_id not in payees:
        return refuse("MANDATE_PAYEE_NOT_ALLOWED", "The payee is not covered by the mandate")
    if str(mandate.get("currency") or "") != currency:
        return refuse("MANDATE_CURRENCY_MISMATCH", "The currency differs from the mandate currency")
    per_payment = _decimal(mandate.get("maxAmountPerPayment"))
    if per_payment is not None and amount > per_payment:
        return refuse("MANDATE_AMOUNT_EXCEEDED", "The amount is above the mandate's per-payment limit")
    max_total = _decimal(mandate.get("maxTotalAmount"))
    used = _decimal(mandate.get("usedAmount")) or Decimal(0)
    if max_total is not None and used + amount > max_total:
        return refuse("MANDATE_TOTAL_EXCEEDED", "The payment would exceed the mandate's total limit")
    max_uses = mandate.get("maxUses")
    used_count = mandate.get("usedCount") or 0
    if isinstance(max_uses, int) and used_count + 1 > max_uses:
        return refuse("MANDATE_USES_EXHAUSTED", "The mandate has no uses left")
    return PreCheckOutcome(ok=True)


def needs_step_up(mandate: dict[str, Any], amount: Decimal) -> bool:
    threshold = _decimal(mandate.get("stepUpThreshold"))
    return threshold is not None and amount > threshold


def _decimal(value: Any) -> Decimal | None:
    if value is None:
        return None
    try:
        return Decimal(str(value))
    except InvalidOperation:
        return None


def _parse_instant(value: Any) -> datetime | None:
    if not isinstance(value, str) or not value:
        return None
    try:
        parsed = datetime.fromisoformat(value)
    except ValueError:
        return None
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed


PAYMENT_TOOL_SCHEMAS: list[dict[str, Any]] = [
    {
        "type": "function",
        "function": {
            "name": LIST_MANDATES_TOOL,
            "description": "List the caller's payment mandates (who the agent may pay, limits, remaining budget).",
            "parameters": {"type": "object", "properties": {}},
        },
    },
    {
        "type": "function",
        "function": {
            "name": PROPOSE_PAYMENT_TOOL,
            "description": (
                "Propose a payment under one of the caller's mandates. This only submits a proposal: "
                "the mandate rules, and the customer's own confirmation above the mandate threshold, "
                "decide whether money moves. Never say a payment was made."
            ),
            "parameters": {
                "type": "object",
                "properties": {
                    "mandate_id": {"type": "string", "description": "Mandate UUID from list_mandates"},
                    "to_account_id": {"type": "integer"},
                    "amount": {"type": "string", "description": "Decimal string, e.g. \"25.00\""},
                    "currency": {"type": "string", "description": "ISO 4217, e.g. USD"},
                    "description": {"type": "string"},
                },
                "required": ["mandate_id", "to_account_id", "amount", "currency"],
            },
        },
    },
]
