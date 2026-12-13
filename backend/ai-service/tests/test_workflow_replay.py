"""Histories recorded before a workflow change must still replay against the current code.

testdata/ holds histories recorded from the code as it was before `research-single-pass` and
`agent-final-turn-answer-v1`. Replaying them catches a change that is not behind its patch.
"""

from pathlib import Path

import pytest
from temporalio.client import WorkflowHistory
from temporalio.worker import Replayer

from temporal.agent_workflow import BankingAgentWorkflow
from temporal.research_workflow import DisputeResearchWorkflow

TESTDATA = Path(__file__).parent / "testdata"


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("history_file", "workflow_id"),
    [
        ("research-multi-agent-history.json", "research-55"),
        ("agent-turn-limit-history.json", "agent-turn-limit"),
    ],
)
async def test_pre_patch_history_replays(history_file: str, workflow_id: str):
    history = WorkflowHistory.from_json(workflow_id, (TESTDATA / history_file).read_text())
    replayer = Replayer(workflows=[DisputeResearchWorkflow, BankingAgentWorkflow])
    await replayer.replay_workflow(history)
