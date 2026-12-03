"""Dataclasses for the agentPaymentV1 workflow."""

from __future__ import annotations

from dataclasses import dataclass


@dataclass
class AgentPaymentInput:
    user_id: str
    mandate_id: str
    to_account_id: int
    amount: str
    currency: str
    description: str | None = None
    auth_token: str = ""


@dataclass
class AgentPaymentResult:
    workflow_id: str
    status: str
    reason: str | None = None
    transaction_id: int | None = None
