"""Deterministic held-transfer review rules (spec section 2.3).

Pure functions, no I/O, so they are safe to call from workflow code. The model
only writes the summary text; it can never change indicators, risk level or
recommendation.
"""

from __future__ import annotations

from decimal import Decimal, InvalidOperation
from typing import Any

from temporal.structured import PROBLEMS_INSTRUCTION, PROBLEMS_PROPERTY

PROMPT_VERSION = "held-review-v1"

AMOUNT_ABOVE_HISTORY = "AMOUNT_ABOVE_HISTORY"
NEW_PAYEE = "NEW_PAYEE"
HIGH_VELOCITY = "HIGH_VELOCITY"
NO_HISTORY = "NO_HISTORY"
PRIOR_HOLDS = "PRIOR_HOLDS"

HIGH_VELOCITY_THRESHOLD = 5
PRIOR_HOLDS_THRESHOLD = 2
MEDIAN_MULTIPLE = Decimal(3)

RECOMMENDATIONS = {"LOW": "RELEASE", "MEDIUM": "ESCALATE", "HIGH": "REJECT"}


def _dec(value: Any) -> Decimal | None:
    if value is None or value == "":
        return None
    try:
        return Decimal(str(value))
    except (InvalidOperation, ValueError):
        return None


def _int(value: Any) -> int:
    try:
        return int(value or 0)
    except (TypeError, ValueError):
        return 0


def compute_indicators(context: dict[str, Any]) -> list[dict[str, str]]:
    txn = context.get("transaction") or {}
    stats = context.get("customerStats") or {}
    amount = _dec(txn.get("amount"))
    median = _dec(stats.get("medianAmount"))
    maximum = _dec(stats.get("maxAmount"))
    indicators: list[dict[str, str]] = []

    if amount is not None:
        above_median = median is not None and median > 0 and amount > MEDIAN_MULTIPLE * median
        above_max = maximum is not None and amount > maximum
        if above_median or above_max:
            parts = []
            if median is not None:
                parts.append(f"median {median}")
            if maximum is not None:
                parts.append(f"largest {maximum}")
            detail = f"Amount {amount} is unusually high against the customer's history ({', '.join(parts)})."
            indicators.append({"code": AMOUNT_ABOVE_HISTORY, "detail": detail[:300]})

    if _int(stats.get("payeePriorTransfers")) == 0:
        indicators.append(
            {"code": NEW_PAYEE, "detail": "No completed transfers to this destination account before."}
        )

    last24h = _int(stats.get("last24hCount"))
    if last24h >= HIGH_VELOCITY_THRESHOLD:
        indicators.append(
            {
                "code": HIGH_VELOCITY,
                "detail": f"{last24h} transactions in the last 24 hours (threshold {HIGH_VELOCITY_THRESHOLD}).",
            }
        )

    if _int(stats.get("completedCount")) == 0:
        days = _int(stats.get("lookbackDays")) or 90
        indicators.append(
            {"code": NO_HISTORY, "detail": f"No completed transactions in the last {days} days."}
        )

    held = _int(stats.get("heldCount"))
    cancelled = _int(stats.get("cancelledCount"))
    if held + cancelled >= PRIOR_HOLDS_THRESHOLD:
        indicators.append(
            {
                "code": PRIOR_HOLDS,
                "detail": f"{held} earlier held and {cancelled} cancelled transactions in the lookback window.",
            }
        )
    return indicators


def risk_level(indicator_count: int) -> str:
    if indicator_count == 0:
        return "LOW"
    if indicator_count <= 2:
        return "MEDIUM"
    return "HIGH"


def evaluate(context: dict[str, Any]) -> tuple[list[dict[str, str]], str, str]:
    """Return (indicators, riskLevel, recommendation)."""
    indicators = compute_indicators(context)
    level = risk_level(len(indicators))
    return indicators, level, RECOMMENDATIONS[level]


def template_summary(context: dict[str, Any], indicators: list[dict[str, str]], level: str, recommendation: str) -> str:
    """Deterministic fallback used when the model output is unusable or blocked."""
    txn = context.get("transaction") or {}
    head = (
        f"Held {str(txn.get('type') or 'transfer').lower()} of {txn.get('amount')} "
        f"assessed as {level} risk; suggested action: {recommendation}."
    )
    if not indicators:
        body = " No risk indicators were raised against the customer's recent history."
    else:
        body = " Indicators: " + "; ".join(f"{i['code']} ({i['detail']})" for i in indicators)
    return (head + body)[:2000]


def summary_prompt(context: dict[str, Any], indicators: list[dict[str, str]], level: str, recommendation: str) -> str:
    """User prompt for the summary model. Aggregates only; no account or user ids."""
    txn = context.get("transaction") or {}
    stats = context.get("customerStats") or {}
    codes = ",".join(i["code"] for i in indicators) or "NONE"
    lines = [
        f"Risk level: {level}",
        f"Recommendation: {recommendation}",
        f"Indicators: {codes}",
        f"Transaction type: {txn.get('type')}",
        f"Amount: {txn.get('amount')}",
    ]
    for ind in indicators:
        lines.append(f"- {ind['code']}: {ind['detail']}")
    lines.append(
        "Customer stats: "
        + ", ".join(f"{k}={stats.get(k)}" for k in sorted(stats))
    )
    return "\n".join(lines)


HELD_REVIEW_SYSTEM_PROMPT = (
    "You write a short plain-language note for a bank operator reviewing a held transfer. "
    "Explain why it was flagged using only the facts given, because the operator acts on this "
    "note. The risk level and recommendation come from deterministic rules and are advisory; "
    "explain them rather than change or contradict them. The operator decides, so don't tell "
    "anyone to move money. " + PROBLEMS_INSTRUCTION
)

HELD_REVIEW_SUMMARY_SCHEMA: dict[str, Any] = {
    "type": "json_schema",
    "json_schema": {
        "name": "held_review_summary",
        "strict": True,
        "schema": {
            "type": "object",
            "properties": {"summary": {"type": "string"}, "problems": PROBLEMS_PROPERTY},
            "required": ["summary", "problems"],
            "additionalProperties": False,
        },
    },
}
