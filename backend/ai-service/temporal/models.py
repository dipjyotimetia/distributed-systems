"""Shared dataclasses for Temporal AI workflows."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any


@dataclass
class LlmMessage:
    role: str
    content: str
    # role="tool": the id of the assistant tool call this answers, and the tool's name.
    tool_call_id: str | None = None
    name: str | None = None
    # role="assistant": the tool calls the model asked for (OpenAI format).
    tool_calls: list[dict[str, Any]] | None = None


@dataclass
class LlmRequest:
    messages: list[LlmMessage]
    # "" means the worker's configured provider (AI_LLM_PROVIDER), resolved in the activity so
    # workflows stay deterministic.
    provider: str = ""
    model: str | None = None
    response_format: dict[str, Any] | None = None
    # A ceiling, not a target: thinking models spend part of it before answering.
    max_tokens: int = 4096
    # None = "auto". "none" keeps the tool definitions (providers need them when the history
    # holds tool calls) but asks for a text answer.
    tool_choice: str | None = None


@dataclass
class LlmResponse:
    content: str
    provider: str
    model: str
    tool_calls: list[dict[str, Any]] = field(default_factory=list)
    duration_ms: int = 0
    claim_key: str | None = None


@dataclass
class GuardrailVerdict:
    allowed: bool
    overridden: bool
    reason: str
    hard_rule: str | None = None


@dataclass
class ToolCall:
    name: str
    arguments: dict[str, Any]
    call_id: str = ""


@dataclass
class ToolResult:
    name: str
    call_id: str
    content: str
    error: str | None = None


@dataclass
class AgentInput:
    message: str
    auth_token: str = ""
    account_id: str | None = None
    locale: str = "en-US"
    conversation_claim: str | None = None
    max_turns: int = 6
    # Authenticated caller id (from the verified JWT); needed for propose_payment.
    user_id: str | None = None


@dataclass
class AgentResult:
    reply: str
    provider: str
    model: str
    tool_trace: list[dict[str, Any]] = field(default_factory=list)
    conversation_claim: str | None = None
    blocked: bool = False
    block_reason: str | None = None


@dataclass
class DisputeResearchInput:
    case_id: int
    auth_token: str = ""
    locale: str = "en-US"


@dataclass
class DisputeDraft:
    reason_code: str
    summary: str
    recommended_action: str
    confidence: float
    evidence_notes: str = ""
    ledger_notes: str = ""
    policy_notes: str = ""


@dataclass
class DisputeResearchResult:
    case_id: int
    draft: DisputeDraft
    conversation_claim: str | None = None
