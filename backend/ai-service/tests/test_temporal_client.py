"""The API waits for workflows it starts by name, so it must say which type the result is."""

import asyncio

import pytest
from temporalio.converter import DataConverter

import temporal.client as temporal_client
from temporal.models import (
    AgentInput,
    AgentResult,
    DisputeDraft,
    DisputeResearchInput,
    DisputeResearchResult,
)


class NamedStartClient:
    """Decodes the result as the SDK does: without a result type, JSON becomes a dict."""

    def __init__(self, result):
        self._result = result

    async def start_workflow(self, _name, _arg, *, result_type=None, **_options):
        converter = DataConverter.default
        payloads = await converter.encode([self._result])
        [decoded] = await converter.decode(payloads, [result_type] if result_type else None)

        class Handle:
            result_run_id = "run"

            async def result(self):
                return decoded

        return Handle()


def use(monkeypatch: pytest.MonkeyPatch, result) -> None:
    async def client():
        return NamedStartClient(result)

    monkeypatch.setattr(temporal_client, "get_client", client)


def test_agent_reply_is_read_from_the_workflow_result(monkeypatch):
    use(monkeypatch, AgentResult(reply="Hello", provider="fixture", model="m"))
    answer = asyncio.run(temporal_client.start_banking_agent(AgentInput(message="Hi")))
    assert answer["reply"] == "Hello"


def test_dispute_draft_is_read_from_the_workflow_result(monkeypatch):
    draft = DisputeDraft(reason_code="UNAUTHORIZED", summary="s", recommended_action="REQUEST_EVIDENCE", confidence=0.8)
    use(monkeypatch, DisputeResearchResult(case_id=7, draft=draft))
    answer = asyncio.run(temporal_client.start_dispute_research(DisputeResearchInput(case_id=7)))
    assert answer["draft"]["reasonCode"] == "UNAUTHORIZED"
