"""Ops incident triage copilot: collect read-only evidence, then write a brief for on-call.

The model never holds authority: it only writes prose (summary, likely cause, suggested runbook
steps). Evidence collection is deterministic and read-only, the guardrail checks the model output,
and any model or guardrail failure falls back to a brief built from the evidence alone.
"""

from __future__ import annotations

import asyncio
from datetime import timedelta

from temporalio import workflow
from temporalio.common import RetryPolicy

with workflow.unsafe.imports_passed_through():
    from temporal.models import GuardrailVerdict, LlmMessage, LlmRequest, LlmResponse
    from temporal.structured import parse_problems
    from temporal.ops_brief import (
        BRIEF_SCHEMA,
        SYSTEM_PROMPT,
        assemble_brief,
        build_prompt,
        fallback_analysis,
        merge_batches,
        parse_llm_brief,
    )
    from temporal.ops_models import (
        OPS_TRIAGE_WORKFLOW,
        EvidenceItem,
        IncidentBrief,
        OpsEvidenceBatch,
        OpsIncidentInput,
        OpsQueryInput,
    )

_EVIDENCE_RETRY = RetryPolicy(maximum_attempts=2, initial_interval=timedelta(seconds=1))


@workflow.defn(name=OPS_TRIAGE_WORKFLOW)
class OpsIncidentTriageWorkflow:
    @workflow.run
    async def run(self, inp: OpsIncidentInput) -> IncidentBrief:
        query = OpsQueryInput(service=inp.service)

        async def _collect(name: str, source: str) -> OpsEvidenceBatch:
            try:
                return await workflow.execute_activity(
                    name,
                    query,
                    result_type=OpsEvidenceBatch,
                    start_to_close_timeout=timedelta(seconds=30),
                    retry_policy=_EVIDENCE_RETRY,
                )
            except Exception as exc:  # noqa: BLE001 - evidence is best effort
                reason = f"{source}: activity failed ({type(exc).__name__})"
                return OpsEvidenceBatch(
                    items=[EvidenceItem(source, f"{name} (evidence unavailable)", reason)],
                    unavailable=[reason],
                )

        batches = await asyncio.gather(
            _collect("queryPrometheus", "prometheus"),
            _collect("findErrorTraces", "jaeger"),
            _collect("findErrorLogs", "loki"),
        )
        evidence, signals, unavailable = merge_batches(list(batches))
        generated_at = workflow.now().isoformat()

        summary, cause, runbook = fallback_analysis(inp, signals, unavailable)
        try:
            resp = await workflow.execute_activity(
                "llmComplete",
                LlmRequest(
                    messages=[
                        LlmMessage(role="system", content=SYSTEM_PROMPT),
                        LlmMessage(role="user", content=build_prompt(inp, evidence)),
                    ],
                    response_format=BRIEF_SCHEMA,
                    max_tokens=2048,
                ),
                result_type=LlmResponse,
                start_to_close_timeout=timedelta(seconds=60),
                retry_policy=RetryPolicy(maximum_attempts=3),
            )
            l_summary, l_cause, l_runbook = parse_llm_brief(resp.content)
            for problem in parse_problems(resp.content):
                workflow.logger.warning("ops brief reported a problem: %s", problem)
            verdict = await workflow.execute_activity(
                "guardrailCheck",
                {"text": "\n".join([l_summary, l_cause, *l_runbook])},
                result_type=GuardrailVerdict,
                start_to_close_timeout=timedelta(seconds=5),
            )
            if verdict.allowed:
                summary, cause, runbook = l_summary, l_cause, l_runbook
            else:
                workflow.logger.warning("ops brief blocked by guardrail: %s", verdict.hard_rule)
        except Exception as exc:  # noqa: BLE001 - deterministic fallback on any model failure
            workflow.logger.warning("ops brief LLM unavailable, using fallback: %s", type(exc).__name__)

        return assemble_brief(inp, evidence, summary, cause, runbook, generated_at)
