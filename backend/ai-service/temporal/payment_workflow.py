"""agentPaymentV1: a mandate-bound payment proposed by the banking agent.

The model never executes anything. This workflow pre-checks the mandate, optionally waits for the
customer's own confirmation (step-up), then asks transactions-service to pay under the mandate.
transactions-service re-checks every rule in the same database transaction as the transfer.
"""

from __future__ import annotations

import asyncio
from datetime import timedelta
from typing import Any

from temporalio import workflow
from temporalio.common import RetryPolicy
from temporalio.exceptions import ActivityError, ApplicationError

with workflow.unsafe.imports_passed_through():
    from temporal.payment_models import AgentPaymentInput, AgentPaymentResult
    from temporal.payment_rules import (
        AWAITING_CONFIRMATION,
        CHECKING,
        CONFIRM_SIGNAL,
        EXECUTED,
        EXECUTING,
        EXPIRED,
        FAILED,
        HELD,
        PAYMENT_WORKFLOW,
        REFUSED,
        REJECT_SIGNAL,
        REJECTED_BY_CUSTOMER,
        STATUS_QUERY,
        needs_step_up,
        normalize_amount,
        parse_amount,
        precheck_mandate,
    )

_READ_RETRY = RetryPolicy(
    initial_interval=timedelta(seconds=1), maximum_interval=timedelta(seconds=10), maximum_attempts=5
)
# Safe to retry for a long time: the Idempotency-Key makes a replay return the original record.
_EXECUTE_RETRY = RetryPolicy(
    initial_interval=timedelta(seconds=1), maximum_interval=timedelta(seconds=30), maximum_attempts=8
)


def _error_code(exc: BaseException) -> str | None:
    """Problem `code` carried by a non-retryable MandateHttpError ApplicationError, if any."""
    cause: BaseException | None = exc.cause if isinstance(exc, ActivityError) else exc
    while cause is not None:
        if isinstance(cause, ApplicationError) and cause.non_retryable and cause.details:
            return str(cause.details[0])
        cause = cause.__cause__
    return None


@workflow.defn(name=PAYMENT_WORKFLOW)
class AgentPaymentWorkflow:
    def __init__(self) -> None:
        self._state: dict[str, Any] = {}
        self._confirmation: dict[str, Any] | None = None
        self._rejected = False

    @workflow.signal(name=CONFIRM_SIGNAL)
    def confirm_payment(self, payload: dict[str, Any]) -> None:
        token = str((payload or {}).get("confirmationToken") or "")
        if token:
            self._confirmation = {
                "confirmationToken": token,
                "authToken": str((payload or {}).get("authToken") or ""),
            }

    @workflow.signal(name=REJECT_SIGNAL)
    def reject_payment(self, payload: dict[str, Any] | None = None) -> None:
        self._rejected = True

    @workflow.query(name=STATUS_QUERY)
    def status(self) -> dict[str, Any]:
        return dict(self._state)

    def _set(self, status: str, reason: str | None = None, transaction_id: int | None = None) -> None:
        self._state["status"] = status
        self._state["reason"] = reason
        if transaction_id is not None:
            self._state["transactionId"] = transaction_id

    def _finish(
        self, status: str, reason: str | None = None, transaction_id: int | None = None
    ) -> AgentPaymentResult:
        self._set(status, reason, transaction_id)
        return AgentPaymentResult(
            workflow_id=workflow.info().workflow_id,
            status=status,
            reason=reason,
            transaction_id=transaction_id,
        )

    @workflow.run
    async def run(self, inp: AgentPaymentInput) -> AgentPaymentResult:
        info = workflow.info()
        self._state = {
            "workflowId": info.workflow_id,
            "status": CHECKING,
            "mandateId": inp.mandate_id,
            "toAccountId": inp.to_account_id,
            "amount": inp.amount,
            "currency": inp.currency,
            "description": inp.description,
            "reason": None,
            "transactionId": None,
            "createdAt": workflow.now().isoformat(),
        }

        amount = parse_amount(inp.amount)
        if amount is None:
            return self._finish(REFUSED, "INVALID_AMOUNT")
        self._state["amount"] = normalize_amount(amount)

        settings = await workflow.execute_activity(
            "paymentSettings", start_to_close_timeout=timedelta(seconds=5), result_type=dict
        )
        if not settings.get("enabled", True):
            return self._finish(REFUSED, "AGENT_PAYMENTS_DISABLED")
        confirm_timeout = int(settings.get("confirmTimeoutSeconds") or 900)

        # 1. Pre-check against the mandate as it stands now.
        try:
            mandate = await workflow.execute_activity(
                "getMandate",
                {"mandate_id": inp.mandate_id, "auth_token": inp.auth_token},
                result_type=dict,
                start_to_close_timeout=timedelta(seconds=20),
                retry_policy=_READ_RETRY,
            )
        except ActivityError as exc:
            code = _error_code(exc)
            if code:
                return self._finish(REFUSED, code)
            return self._finish(FAILED, "MANDATE_LOOKUP_FAILED")

        outcome = precheck_mandate(
            mandate,
            to_account_id=inp.to_account_id,
            amount=amount,
            currency=inp.currency,
            now=workflow.now(),
        )
        if not outcome.ok:
            return self._finish(REFUSED, outcome.code)

        # 2. Step-up: the customer, not the model, approves larger payments.
        confirmation_token: str | None = None
        auth_token = inp.auth_token
        if needs_step_up(mandate, amount):
            self._set(AWAITING_CONFIRMATION)
            try:
                await workflow.wait_condition(
                    lambda: self._confirmation is not None or self._rejected,
                    timeout=timedelta(seconds=confirm_timeout),
                )
            except asyncio.TimeoutError:
                return self._finish(EXPIRED, "CONFIRMATION_TIMEOUT")
            if self._rejected:
                return self._finish(REJECTED_BY_CUSTOMER, "CUSTOMER_REJECTED")
            assert self._confirmation is not None
            confirmation_token = self._confirmation["confirmationToken"]
            # The signal carries the caller's current JWT (the original one may have expired).
            auth_token = self._confirmation["authToken"] or auth_token

        # 3. Execute under the mandate, idempotently.
        self._set(EXECUTING)
        body: dict[str, Any] = {
            "toAccountId": inp.to_account_id,
            "amount": normalize_amount(amount),
            "currency": inp.currency,
            "description": inp.description,
            "agentRunId": info.workflow_id,
        }
        if confirmation_token:
            body["confirmationToken"] = confirmation_token
        try:
            record = await workflow.execute_activity(
                "executeMandatePayment",
                {
                    "mandate_id": inp.mandate_id,
                    "auth_token": auth_token,
                    "idempotency_key": f"agentpay:{info.workflow_id}",
                    "body": body,
                },
                result_type=dict,
                start_to_close_timeout=timedelta(seconds=30),
                retry_policy=_EXECUTE_RETRY,
            )
        except ActivityError as exc:
            code = _error_code(exc)
            if code:
                return self._finish(REFUSED, code)
            return self._finish(FAILED, "EXECUTION_FAILED")

        raw_id = record.get("id", record.get("transactionId"))
        transaction_id = int(raw_id) if raw_id is not None else None
        held = str(record.get("status") or "").upper() == "HELD"
        return self._finish(HELD if held else EXECUTED, None, transaction_id)
