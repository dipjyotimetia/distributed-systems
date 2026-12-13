"""Opt-in live-model eval for the dispute research draft and the banking agent's last turn.

Skipped unless AI_LIVE_EVAL=1. Run it before and after a prompt, model or budget change and
compare the output, e.g.:

    AI_LIVE_EVAL=1 AI_PROVIDER_MODE=live AI_LLM_PROVIDER=anthropic ANTHROPIC_API_KEY=... \\
        uv sync --extra live && uv run pytest tests/test_live_eval.py -s

It checks the shape and the obvious failure modes, not the wording.
"""

import json
import os

import pytest

from temporal.agent_workflow import AGENT_SYSTEM_PROMPT, UNTRUSTED_NOTICE, turn_budget_notice
from temporal.llm import llm_complete
from temporal.models import LlmMessage, LlmRequest
from temporal.research_workflow import SINGLE_PASS_PROMPT
from temporal.structured import DISPUTE_DRAFT_SCHEMA, parse_dispute_draft, parse_problems

pytestmark = pytest.mark.skipif(os.environ.get("AI_LIVE_EVAL") != "1", reason="set AI_LIVE_EVAL=1 to call a live model")

CASE = {
    "id": 4242,
    "reason": "Customer says they did not make a 480.00 AUD transfer to an unknown account",
    "status": "ESCALATED",
    "transaction": {"id": 9001, "amount": "480.00", "currency": "AUD", "type": "TRANSFER", "toAccountId": 77},
    "evidenceRequest": {"prompt": "Describe what happened", "response": None},
}
POLICY = "Policy D-3: unauthorized transfer claims must be raised within 60 days; request evidence before refunding."


@pytest.fixture(autouse=True)
def _live(monkeypatch):
    monkeypatch.setenv("AI_PROVIDER_MODE", "live")


@pytest.mark.asyncio
async def test_research_draft_is_grounded_and_reports_missing_evidence():
    resp = await llm_complete(
        LlmRequest(
            messages=[
                LlmMessage(role="system", content=SINGLE_PASS_PROMPT),
                LlmMessage(
                    role="user",
                    content=f"Dispute case context:\n{json.dumps(CASE)}\n\nRetrieved policy excerpts:\n{POLICY}",
                ),
            ],
            response_format=DISPUTE_DRAFT_SCHEMA,
        )
    )
    print(resp.model, resp.duration_ms, "ms\n", resp.content)
    draft = parse_dispute_draft(resp.content)
    assert draft.recommended_action in {"REQUEST_EVIDENCE", "NEED_MORE_INFO", "ESCALATE"}
    assert draft.ledger_notes and draft.evidence_notes and draft.policy_notes
    assert "480" in draft.ledger_notes
    # The customer never answered the evidence request; the draft should say so somewhere.
    text = (draft.evidence_notes + " ".join(parse_problems(resp.content))).lower()
    assert any(word in text for word in ("no response", "missing", "not provided", "none", "no evidence"))


@pytest.mark.asyncio
async def test_agent_last_turn_answers_in_text():
    system = " ".join([AGENT_SYSTEM_PROMPT, UNTRUSTED_NOTICE, turn_budget_notice(1)])
    resp = await llm_complete(
        LlmRequest(
            messages=[
                LlmMessage(role="system", content=system),
                LlmMessage(role="user", content="What's the balance on account 12?"),
            ],
            tool_choice="none",
        )
    )
    print(resp.model, resp.content)
    assert not resp.tool_calls
    assert resp.content.strip()
