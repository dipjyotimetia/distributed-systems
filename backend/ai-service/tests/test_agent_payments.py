"""Mandate-bound agent payments: workflow, agent integration and HTTP endpoints.

Runs against the Temporal time-skipping test environment; transactions-service is mocked with
respx at the HTTP boundary so the real activities (token forwarding, Idempotency-Key, error
mapping) are exercised.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import time
import uuid

import httpx
import pytest
import respx
from fastapi import FastAPI
from temporalio.testing import WorkflowEnvironment
from temporalio.worker import Worker

import agent_payments_api
from temporal import client as temporal_client
from temporal.agent_workflow import BankingAgentWorkflow
from temporal.claim_check import claim_check_get, claim_check_put
from temporal.guardrails import guardrail_check
from temporal.llm import llm_complete
from temporal.mandate_tools import (
    execute_mandate_payment,
    get_mandate,
    list_mandates,
    payment_settings,
)
from temporal.models import AgentInput
from temporal.payment_models import AgentPaymentInput, AgentPaymentResult
from temporal.payment_workflow import AgentPaymentWorkflow
from temporal.tools import execute_tool

BASE = "http://transactions.test"
MANDATES = f"{BASE}/api/v1/transactions/mandates"
MANDATE_ID = "6f1c1a52-0e0c-4c53-9a54-2f4f0f4a9a11"
QUEUE = "test-ai"
SECRET = "unit-test-jwt-secret-that-is-long-enough-for-hs256"

PAYMENT_ACTIVITIES = [get_mandate, list_mandates, execute_mandate_payment, payment_settings]
AGENT_ACTIVITIES = [
    llm_complete,
    guardrail_check,
    execute_tool,
    claim_check_put,
    claim_check_get,
    *PAYMENT_ACTIVITIES,
]


@pytest.fixture(autouse=True)
def _env(monkeypatch, tmp_path):
    monkeypatch.setenv("AI_PROVIDER_MODE", "fixture")
    monkeypatch.delenv("AI_TOOLS_LIVE", raising=False)
    monkeypatch.delenv("AGENT_PAYMENTS_ENABLED", raising=False)
    monkeypatch.setenv("CLAIM_CHECK_DIR", str(tmp_path))
    monkeypatch.setenv("TRANSACTIONS_SERVICE_URL", BASE)
    monkeypatch.setenv("AGENT_PAYMENT_CONFIRM_TIMEOUT_SECONDS", "900")
    monkeypatch.setenv("JWT_SECRET", SECRET)


def mandate(**overrides):
    base = {
        "id": MANDATE_ID,
        "fromAccountId": 101,
        "payeeAccountIds": [202, 303],
        "currency": "USD",
        "maxAmountPerPayment": "200.0000",
        "maxTotalAmount": "500.0000",
        "maxUses": 5,
        "stepUpThreshold": None,
        "validUntil": "2099-01-01T00:00:00Z",
        "purpose": "Rent",
        "status": "ACTIVE",
        "usedAmount": "0.0000",
        "usedCount": 0,
        "remainingAmount": "500.0000",
    }
    base.update(overrides)
    return base


def problem(code: str, status: int):
    return httpx.Response(status, json={"code": code, "title": code, "status": status})


def payment_input(amount="25.00", to=202, currency="USD", token="cust-jwt") -> AgentPaymentInput:
    return AgentPaymentInput(
        user_id="42",
        mandate_id=MANDATE_ID,
        to_account_id=to,
        amount=amount,
        currency=currency,
        description="Rent",
        auth_token=token,
    )


async def _wait_status(handle, wanted: str, tries: int = 100) -> dict:
    for _ in range(tries):
        state = await handle.query("status")
        if state["status"] == wanted:
            return state
        await asyncio.sleep(0.05)
    raise AssertionError(f"never reached {wanted}: {state}")


class Harness:
    def __init__(self, env: WorkflowEnvironment):
        self.env = env

    async def start(self, inp: AgentPaymentInput, wf_id: str | None = None):
        return await self.env.client.start_workflow(
            AgentPaymentWorkflow.run,
            inp,
            id=wf_id or f"agent-pay-u42-{uuid.uuid4()}",
            task_queue=QUEUE,
        )


@pytest.fixture
async def harness():
    async with await WorkflowEnvironment.start_time_skipping() as env:
        async with Worker(
            env.client,
            task_queue=QUEUE,
            workflows=[AgentPaymentWorkflow, BankingAgentWorkflow],
            activities=AGENT_ACTIVITIES,
        ):
            yield Harness(env)


# --- agentPaymentV1 -----------------------------------------------------------------------


async def test_happy_path_without_step_up_executes_with_idempotency_key(harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate())
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments").respond(
            201, json={"id": 77, "status": "COMPLETED"}
        )
        handle = await harness.start(payment_input())
        result = await handle.result()
    assert result.status == "EXECUTED"
    assert result.transaction_id == 77
    request = pay.calls.last.request
    assert request.headers["Idempotency-Key"] == f"agentpay:{handle.id}"
    assert request.headers["Authorization"] == "Bearer cust-jwt"
    body = json.loads(request.content)
    assert body == {
        "toAccountId": 202,
        "amount": "25.00",
        "currency": "USD",
        "description": "Rent",
        "agentRunId": handle.id,
    }
    state = await handle.query("status")
    assert state["status"] == "EXECUTED" and state["transactionId"] == 77
    assert state["mandateId"] == MANDATE_ID and state["toAccountId"] == 202


async def test_held_transfer_reports_held(harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate())
        router.post(f"{MANDATES}/{MANDATE_ID}/payments").respond(201, json={"id": 78, "status": "HELD"})
        result = await (await harness.start(payment_input())).result()
    assert (result.status, result.transaction_id) == ("HELD", 78)


async def test_step_up_waits_for_confirmation_and_forwards_tokens(harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate(stepUpThreshold="50.0000"))
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments").respond(
            201, json={"id": 90, "status": "PENDING"}
        )
        handle = await harness.start(payment_input(amount="100.00"))
        await _wait_status(handle, "AWAITING_CONFIRMATION")
        assert pay.call_count == 0
        await handle.signal(
            "confirmPaymentV1", {"confirmationToken": "conf-token", "authToken": "fresh-jwt"}
        )
        result = await handle.result()
    assert result.status == "EXECUTED" and result.transaction_id == 90
    request = pay.calls.last.request
    assert request.headers["Authorization"] == "Bearer fresh-jwt"
    assert json.loads(request.content)["confirmationToken"] == "conf-token"


async def test_amount_at_threshold_does_not_need_step_up(harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate(stepUpThreshold="50.0000"))
        router.post(f"{MANDATES}/{MANDATE_ID}/payments").respond(201, json={"id": 1, "status": "COMPLETED"})
        result = await (await harness.start(payment_input(amount="50.00"))).result()
    assert result.status == "EXECUTED"


async def test_reject_signal_ends_as_rejected_by_customer(harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate(stepUpThreshold="10"))
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments")
        handle = await harness.start(payment_input(amount="100"))
        await _wait_status(handle, "AWAITING_CONFIRMATION")
        await handle.signal("rejectPaymentV1", {})
        result = await handle.result()
    assert result.status == "REJECTED_BY_CUSTOMER"
    assert pay.call_count == 0


async def test_confirmation_timeout_expires(harness, monkeypatch):
    monkeypatch.setenv("AGENT_PAYMENT_CONFIRM_TIMEOUT_SECONDS", "60")
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate(stepUpThreshold="10"))
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments")
        result = await (await harness.start(payment_input(amount="100"))).result()
    assert result.status == "EXPIRED"
    assert pay.call_count == 0


@pytest.mark.parametrize(
    ("mandate_overrides", "inp", "code"),
    [
        ({}, {"to": 999}, "MANDATE_PAYEE_NOT_ALLOWED"),
        ({}, {"amount": "200.01"}, "MANDATE_AMOUNT_EXCEEDED"),
        ({}, {"currency": "EUR"}, "MANDATE_CURRENCY_MISMATCH"),
        ({"status": "REVOKED"}, {}, "MANDATE_INACTIVE"),
        ({"status": "EXHAUSTED"}, {}, "MANDATE_INACTIVE"),
        ({"status": "EXPIRED"}, {}, "MANDATE_EXPIRED"),
        ({"validUntil": "2001-01-01T00:00:00Z"}, {}, "MANDATE_EXPIRED"),
        ({"usedAmount": "490.0000"}, {"amount": "25.00"}, "MANDATE_TOTAL_EXCEEDED"),
        ({"usedCount": 5}, {}, "MANDATE_USES_EXHAUSTED"),
        ({}, {"amount": "-5"}, "INVALID_AMOUNT"),
        ({}, {"amount": "abc"}, "INVALID_AMOUNT"),
    ],
)
async def test_precheck_refusals_never_call_the_payment_endpoint(harness, mandate_overrides, inp, code):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate(**mandate_overrides))
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments")
        handle = await harness.start(payment_input(**inp))
        result = await handle.result()
    assert result.status == "REFUSED"
    assert result.reason == code
    assert pay.call_count == 0
    assert (await handle.query("status"))["reason"] == code


async def test_unknown_mandate_is_refused_with_server_code(harness):
    with respx.mock(assert_all_called=False) as router:
        get = router.get(f"{MANDATES}/{MANDATE_ID}").mock(return_value=problem("MANDATE_NOT_FOUND", 404))
        result = await (await harness.start(payment_input())).result()
    assert (result.status, result.reason) == ("REFUSED", "MANDATE_NOT_FOUND")
    assert get.call_count == 1  # 4xx is non-retryable


async def test_server_422_is_refused_with_code_and_not_retried(harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate())
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments").mock(
            return_value=problem("MANDATE_TOTAL_EXCEEDED", 422)
        )
        result = await (await harness.start(payment_input())).result()
    assert (result.status, result.reason) == ("REFUSED", "MANDATE_TOTAL_EXCEEDED")
    assert pay.call_count == 1


async def test_server_428_without_confirmation_is_refused(harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate())
        router.post(f"{MANDATES}/{MANDATE_ID}/payments").mock(
            return_value=problem("MANDATE_STEP_UP_REQUIRED", 428)
        )
        result = await (await harness.start(payment_input())).result()
    assert (result.status, result.reason) == ("REFUSED", "MANDATE_STEP_UP_REQUIRED")


async def test_503_then_201_retries_once_with_same_idempotency_key(harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate())
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments").mock(
            side_effect=[httpx.Response(503), httpx.Response(201, json={"id": 5, "status": "COMPLETED"})]
        )
        handle = await harness.start(payment_input())
        result = await handle.result()
    assert result.status == "EXECUTED" and result.transaction_id == 5
    assert pay.call_count == 2
    keys = {call.request.headers["Idempotency-Key"] for call in pay.calls}
    assert keys == {f"agentpay:{handle.id}"}


async def test_payments_disabled_refuses_in_child_workflow(harness, monkeypatch):
    monkeypatch.setenv("AGENT_PAYMENTS_ENABLED", "false")
    with respx.mock(assert_all_called=False) as router:
        get = router.get(f"{MANDATES}/{MANDATE_ID}")
        result = await (await harness.start(payment_input())).result()
    assert (result.status, result.reason) == ("REFUSED", "AGENT_PAYMENTS_DISABLED")
    assert get.call_count == 0


# --- agent integration --------------------------------------------------------------------


async def test_agent_pay_message_starts_child_workflow(harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate())
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments").respond(
            201, json={"id": 11, "status": "COMPLETED"}
        )
        result = await harness.env.client.execute_workflow(
            BankingAgentWorkflow.run,
            AgentInput(
                message=f"Please pay 25.00 USD to 202 using mandate {MANDATE_ID}",
                auth_token="cust-jwt",
                user_id="42",
            ),
            id="agent-chat-pay-1",
            task_queue=QUEUE,
        )
        assert not result.blocked
        trace = [t for t in result.tool_trace if t["tool"] == "propose_payment"]
        assert len(trace) == 1 and not trace[0]["error"]
        proposal = json.loads(trace[0]["preview"])
        wf_id = proposal["workflowId"]
        assert wf_id.startswith("agent-pay-u42-")
        assert proposal["status"] == "SUBMITTED"
        child = harness.env.client.get_workflow_handle(wf_id)
        child_result = await harness.env.client.get_workflow_handle(wf_id, result_type=AgentPaymentResult).result()
    assert child_result.status == "EXECUTED"
    assert pay.call_count == 1
    assert "submitted" in result.reply.lower()


async def test_agent_cannot_propose_without_identified_caller(harness):
    with respx.mock(assert_all_called=False) as router:
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments")
        result = await harness.env.client.execute_workflow(
            BankingAgentWorkflow.run,
            AgentInput(message=f"pay 25.00 USD to 202 using mandate {MANDATE_ID}", auth_token="x"),
            id="agent-chat-pay-anon",
            task_queue=QUEUE,
        )
    trace = [t for t in result.tool_trace if t["tool"] == "propose_payment"]
    assert trace and trace[0]["error"]
    assert pay.call_count == 0


async def test_agent_does_not_offer_payment_tools_when_disabled(harness, monkeypatch):
    monkeypatch.setenv("AGENT_PAYMENTS_ENABLED", "false")
    result = await harness.env.client.execute_workflow(
        BankingAgentWorkflow.run,
        AgentInput(message=f"pay 25.00 USD to 202 using mandate {MANDATE_ID}", user_id="42"),
        id="agent-chat-pay-off",
        task_queue=QUEUE,
    )
    # The fixture model no longer emits propose_payment; the guardrail also refuses it
    # (see test_guardrails.test_payment_tools_blocked_when_disabled).
    assert not result.blocked
    assert not any(t["tool"] == "propose_payment" for t in result.tool_trace)


async def test_plain_message_containing_pay_without_details_falls_through(harness):
    result = await harness.env.client.execute_workflow(
        BankingAgentWorkflow.run,
        AgentInput(message="How do I pay my bill?", user_id="42"),
        id="agent-chat-pay-plain",
        task_queue=QUEUE,
    )
    assert not result.blocked
    assert "Fixture banking agent reply" in result.reply


async def test_list_mandates_tool_forwards_token():
    with respx.mock(assert_all_called=False) as router:
        route = router.get(MANDATES).respond(200, json=[mandate()])
        result = await execute_tool({"name": "list_mandates", "arguments": {}, "auth_token": "cust-jwt"})
    assert result.error is None
    assert json.loads(result.content)[0]["id"] == MANDATE_ID
    assert route.calls.last.request.headers["Authorization"] == "Bearer cust-jwt"


async def test_list_mandates_tool_reports_client_errors_to_the_model():
    with respx.mock(assert_all_called=False) as router:
        router.get(MANDATES).mock(return_value=problem("UNAUTHENTICATED", 401))
        result = await execute_tool({"name": "list_mandates", "arguments": {}, "auth_token": "bad"})
    assert result.error and "UNAUTHENTICATED" in result.error


# --- HTTP endpoints -----------------------------------------------------------------------


def mint_jwt(user_id: int, secret: str = SECRET, exp_offset: int = 3600) -> str:
    def b64(data: bytes) -> str:
        return base64.urlsafe_b64encode(data).rstrip(b"=").decode()

    header = b64(json.dumps({"alg": "HS256", "typ": "JWT"}).encode())
    claims = b64(json.dumps({"userId": user_id, "sub": "x", "iss": "banking-user-service", "aud": "banking-api", "exp": int(time.time()) + exp_offset}).encode())
    signature = hmac.new(secret.encode(), f"{header}.{claims}".encode(), hashlib.sha256).digest()
    return f"{header}.{claims}.{b64(signature)}"


@pytest.fixture
async def api(harness, monkeypatch):
    async def fake_client():
        return harness.env.client

    monkeypatch.setattr(temporal_client, "get_client", fake_client)
    app = FastAPI()
    app.include_router(agent_payments_api.router)
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://ai.test") as http:
        yield http


def auth(user_id: int = 42) -> dict[str, str]:
    return {"Authorization": f"Bearer {mint_jwt(user_id)}"}


async def test_endpoints_require_a_verified_token(api):
    resp = await api.get("/api/v1/agent/payments/agent-pay-u42-x")
    assert resp.status_code == 401
    forged = {"Authorization": f"Bearer {mint_jwt(42, secret='some-other-secret-value-0123456789abcdef')}"}
    assert (await api.get("/api/v1/agent/payments/agent-pay-u42-x", headers=forged)).status_code == 401
    expired = {"Authorization": f"Bearer {mint_jwt(42, exp_offset=-10)}"}
    assert (await api.get("/api/v1/agent/payments/agent-pay-u42-x", headers=expired)).status_code == 401


async def test_foreign_or_malformed_workflow_ids_are_404(api, harness):
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate(stepUpThreshold="1"))
        other = await harness.start(payment_input(amount="100"), wf_id="agent-pay-u43-abc")
        await _wait_status(other, "AWAITING_CONFIRMATION")
        for path in ("", "/confirm", "/reject"):
            method = api.get if path == "" else api.post
            resp = await method(f"/api/v1/agent/payments/agent-pay-u43-abc{path}", headers=auth(42))
            assert resp.status_code == 404, path
        # u4 must not match u42's prefix either
        resp = await api.get("/api/v1/agent/payments/agent-pay-u424-abc", headers=auth(42))
        assert resp.status_code == 404
        resp = await api.get("/api/v1/agent/payments/banking-agent-1", headers=auth(42))
        assert resp.status_code == 404
        await other.signal("rejectPaymentV1", {})


async def test_unknown_own_workflow_is_404(api):
    resp = await api.get("/api/v1/agent/payments/agent-pay-u42-does-not-exist", headers=auth(42))
    assert resp.status_code == 404


async def test_get_confirm_flow_over_http(api, harness):
    wf_id = "agent-pay-u42-http-1"
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate(stepUpThreshold="50"))
        confirmation = router.post(f"{MANDATES}/{MANDATE_ID}/confirmations").respond(
            201, json={"confirmationToken": "tok-123", "expiresAt": "2099-01-01T00:00:00Z"}
        )
        pay = router.post(f"{MANDATES}/{MANDATE_ID}/payments").respond(
            201, json={"id": 31, "status": "COMPLETED"}
        )
        handle = await harness.start(payment_input(amount="100.00", token="old-jwt"), wf_id=wf_id)
        await _wait_status(handle, "AWAITING_CONFIRMATION")

        resp = await api.get(f"/api/v1/agent/payments/{wf_id}", headers=auth(42))
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "AWAITING_CONFIRMATION"
        assert body["workflowId"] == wf_id and body["mandateId"] == MANDATE_ID
        assert body["toAccountId"] == 202 and body["amount"] == "100.00" and body["currency"] == "USD"

        headers = auth(42)
        resp = await api.post(f"/api/v1/agent/payments/{wf_id}/confirm", headers=headers)
        assert resp.status_code == 202, resp.text
        sent = confirmation.calls.last.request
        assert sent.headers["Authorization"] == headers["Authorization"]
        assert json.loads(sent.content) == {"toAccountId": 202, "amount": "100.00", "agentRunId": wf_id}

        result = await handle.result()
        assert result.status == "EXECUTED"
        paid = pay.calls.last.request
        assert paid.headers["Authorization"] == headers["Authorization"]
        assert json.loads(paid.content)["confirmationToken"] == "tok-123"

        again = await api.post(f"/api/v1/agent/payments/{wf_id}/confirm", headers=headers)
        assert again.status_code == 409
        assert again.headers["content-type"].startswith("application/problem+json")


async def test_confirm_surfaces_server_refusal_and_does_not_signal(api, harness):
    wf_id = "agent-pay-u42-http-2"
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate(stepUpThreshold="50"))
        router.post(f"{MANDATES}/{MANDATE_ID}/confirmations").mock(
            return_value=problem("MANDATE_INACTIVE", 409)
        )
        handle = await harness.start(payment_input(amount="100"), wf_id=wf_id)
        await _wait_status(handle, "AWAITING_CONFIRMATION")
        resp = await api.post(f"/api/v1/agent/payments/{wf_id}/confirm", headers=auth(42))
        assert resp.status_code == 409
        assert resp.json()["code"] == "MANDATE_INACTIVE"
        assert (await handle.query("status"))["status"] == "AWAITING_CONFIRMATION"
        await handle.signal("rejectPaymentV1", {})


async def test_reject_over_http(api, harness):
    wf_id = "agent-pay-u42-http-3"
    with respx.mock(assert_all_called=False) as router:
        router.get(f"{MANDATES}/{MANDATE_ID}").respond(200, json=mandate(stepUpThreshold="50"))
        handle = await harness.start(payment_input(amount="100"), wf_id=wf_id)
        await _wait_status(handle, "AWAITING_CONFIRMATION")
        resp = await api.post(f"/api/v1/agent/payments/{wf_id}/reject", headers=auth(42))
        assert resp.status_code == 202
        assert (await handle.result()).status == "REJECTED_BY_CUSTOMER"
        again = await api.post(f"/api/v1/agent/payments/{wf_id}/reject", headers=auth(42))
        assert again.status_code == 409


async def test_endpoints_return_503_when_disabled(api, monkeypatch):
    monkeypatch.setenv("AGENT_PAYMENTS_ENABLED", "false")
    for method, path in [
        ("get", "/api/v1/agent/payments"),
        ("get", "/api/v1/agent/payments/agent-pay-u42-x"),
        ("post", "/api/v1/agent/payments/agent-pay-u42-x/confirm"),
        ("post", "/api/v1/agent/payments/agent-pay-u42-x/reject"),
    ]:
        resp = await getattr(api, method)(path, headers=auth(42))
        assert resp.status_code == 503, path
        assert resp.json()["code"] == "AGENT_PAYMENTS_DISABLED"


async def test_list_payments_builds_prefix_query_and_orders_running_first(monkeypatch):
    class Status:
        def __init__(self, name):
            self.name = name

    class Execution:
        def __init__(self, id, running, started):
            self.id = id
            self.status = Status("RUNNING" if running else "COMPLETED")
            self.start_time = started

    from datetime import datetime, timezone

    rows = [
        Execution("agent-pay-u42-old-running", True, datetime(2026, 1, 1, tzinfo=timezone.utc)),
        Execution("agent-pay-u42-new-done", False, datetime(2026, 3, 1, tzinfo=timezone.utc)),
        Execution("agent-pay-u42-new-running", True, datetime(2026, 2, 1, tzinfo=timezone.utc)),
    ]
    seen = {}

    class FakeHandle:
        def __init__(self, id):
            self.id = id

        async def query(self, name, result_type=None):
            return {"workflowId": self.id, "status": "X"}

    class FakeClient:
        def list_workflows(self, query, limit=None):
            seen["query"] = query

            async def gen():
                for row in rows:
                    yield row

            return gen()

        def get_workflow_handle(self, id):
            return FakeHandle(id)

    async def fake_client():
        return FakeClient()

    monkeypatch.setattr(temporal_client, "get_client", fake_client)
    app = FastAPI()
    app.include_router(agent_payments_api.router)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://ai.test") as http:
        resp = await http.get("/api/v1/agent/payments", headers=auth(42))
    assert resp.status_code == 200
    assert seen["query"] == 'WorkflowType = "agentPaymentV1" AND WorkflowId STARTS_WITH "agent-pay-u42-"'
    assert [r["workflowId"] for r in resp.json()] == [
        "agent-pay-u42-new-running",
        "agent-pay-u42-old-running",
        "agent-pay-u42-new-done",
    ]
