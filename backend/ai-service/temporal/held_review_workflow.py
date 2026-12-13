"""heldTransferReviewV1: advisory review of a HELD transfer (spec section 2.3).

Indicators, risk level and recommendation are computed here in code. The model
only writes the plain-language summary, behind a guardrail, with a deterministic
template as the fallback. The workflow never releases or rejects the transfer.
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from datetime import timedelta
from typing import Any

from temporalio import workflow
from temporalio.common import RetryPolicy
from temporalio.exceptions import ActivityError

with workflow.unsafe.imports_passed_through():
    from temporal.held_review_rules import (
        HELD_REVIEW_SUMMARY_SCHEMA,
        HELD_REVIEW_SYSTEM_PROMPT,
        PROMPT_VERSION,
        evaluate,
        summary_prompt,
        template_summary,
    )
    from temporal.models import GuardrailVerdict, LlmMessage, LlmRequest, LlmResponse
    from temporal.structured import parse_problems

HELD_REVIEW_WORKFLOW = "heldTransferReviewV1"


@dataclass
class HeldReviewInput:
    transaction_id: int


@dataclass
class HeldReviewResult:
    transaction_id: int
    status: str  # SAVED | NOT_HELD
    risk_level: str = ""
    recommendation: str = ""
    summary_source: str = ""  # model | template


@workflow.defn(name=HELD_REVIEW_WORKFLOW)
class HeldTransferReviewWorkflow:
    @workflow.run
    async def run(self, inp: HeldReviewInput) -> HeldReviewResult:
        context: dict[str, Any] = await workflow.execute_activity(
            "getHeldReviewContext",
            inp.transaction_id,
            start_to_close_timeout=timedelta(seconds=20),
            retry_policy=RetryPolicy(maximum_attempts=5),
        )
        txn = context.get("transaction") or {}
        if txn.get("status") and txn.get("status") != "HELD":
            return HeldReviewResult(inp.transaction_id, "NOT_HELD")

        indicators, level, recommendation = evaluate(context)

        summary, model = await self._summarize(context, indicators, level, recommendation)
        source = "model" if model is not None else "template"
        if model is None:
            summary = template_summary(context, indicators, level, recommendation)

        review = {
            "riskLevel": level,
            "recommendation": recommendation,
            "summary": summary[:2000],
            "indicators": indicators,
            "model": model,
            "promptVersion": PROMPT_VERSION,
            "workflowId": workflow.info().workflow_id,
        }
        saved = await workflow.execute_activity(
            "saveHeldAiReview",
            {"transaction_id": inp.transaction_id, "review": review},
            start_to_close_timeout=timedelta(seconds=20),
            retry_policy=RetryPolicy(maximum_attempts=5),
        )
        if not saved.get("saved"):
            return HeldReviewResult(inp.transaction_id, "NOT_HELD", level, recommendation, source)
        return HeldReviewResult(inp.transaction_id, "SAVED", level, recommendation, source)

    async def _summarize(
        self,
        context: dict[str, Any],
        indicators: list[dict[str, str]],
        level: str,
        recommendation: str,
    ) -> tuple[str, str | None]:
        """Return (summary, model) or ("", None) when the template must be used."""
        try:
            resp = await workflow.execute_activity(
                "llmComplete",
                LlmRequest(
                    messages=[
                        LlmMessage(role="system", content=HELD_REVIEW_SYSTEM_PROMPT),
                        LlmMessage(
                            role="user",
                            content=summary_prompt(context, indicators, level, recommendation),
                        ),
                    ],
                    response_format=HELD_REVIEW_SUMMARY_SCHEMA,
                    max_tokens=1024,
                ),
                result_type=LlmResponse,
                start_to_close_timeout=timedelta(seconds=60),
                retry_policy=RetryPolicy(maximum_attempts=3),
            )
            parsed = json.loads(resp.content)
            for problem in parse_problems(parsed):
                workflow.logger.warning("held review summary reported a problem: %s", problem)
            text = str(parsed.get("summary") or "").strip()
            if not text:
                return "", None
            verdict = await workflow.execute_activity(
                "guardrailCheck",
                {"text": text},
                result_type=GuardrailVerdict,
                start_to_close_timeout=timedelta(seconds=5),
            )
            if not verdict.allowed:
                return "", None
            return text[:2000], resp.model
        except (ActivityError, ValueError, AttributeError):
            return "", None
