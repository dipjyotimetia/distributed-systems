import re
import time

import httpx
import jwt
import pytest
import respx
from fastapi.testclient import TestClient

from main import PROVIDER_URLS, app

SECRET = "unit-test-jwt-secret-that-is-long-enough-for-hs256"


@pytest.fixture(autouse=True)
def _jwt_secret(monkeypatch):
    monkeypatch.setenv("JWT_SECRET", SECRET)


def auth() -> dict:
    token = jwt.encode({"userId": 7, "iss": "banking-user-service", "aud": "banking-api", "exp": int(time.time()) + 300}, SECRET, algorithm="HS256")
    return {"Authorization": f"Bearer {token}"}


LLM_REPLY = "Balance looks healthy 💰"


def _anthropic_body(text: str) -> dict:
    return {"content": [{"text": text}]}


def _openai_body(text: str) -> dict:
    return {"choices": [{"message": {"content": text}}]}


def _gemini_body(text: str) -> dict:
    return {"candidates": [{"content": {"parts": [{"text": text}]}}]}


def _mock_providers_with_reply(text: str):
    respx.post(PROVIDER_URLS["anthropic"]).mock(return_value=httpx.Response(200, json=_anthropic_body(text)))
    respx.post(PROVIDER_URLS["openai"]).mock(return_value=httpx.Response(200, json=_openai_body(text)))
    respx.post(url__regex=re.compile(re.escape(PROVIDER_URLS["gemini_base"]) + r"\?key=.*")).mock(
        return_value=httpx.Response(200, json=_gemini_body(text))
    )
    respx.post(PROVIDER_URLS["xai"]).mock(return_value=httpx.Response(200, json=_openai_body(text)))
    respx.post(PROVIDER_URLS["openrouter"]).mock(return_value=httpx.Response(200, json=_openai_body(text)))


@respx.mock
def test_chat_western_locale_allows_model_emoji():
    _mock_providers_with_reply(LLM_REPLY)
    client = TestClient(app, raise_server_exceptions=False)

    response = client.post(
        "/api/v1/chat",
        headers=auth(),
        json={
            "message": "What is my checking balance?",
            "accountContext": "Account: checking, balance: 1234.56",
            "locale": "en-US",
        },
    )

    assert response.status_code == 200
    assert response.json()["results"][0]["message"] == LLM_REPLY


@respx.mock
def test_chat_korean_locale_keeps_delivery_error():
    _mock_providers_with_reply("잔액이 안정적입니다 💰")
    client = TestClient(app, raise_server_exceptions=False)

    response = client.post(
        "/api/v1/chat",
        headers=auth(),
        json={
            "message": "내 계좌 잔액을 알려 주세요.",
            "accountContext": "Account: checking, balance: 1234.56",
            "locale": "ko-KR",
        },
    )

    assert response.status_code == 500
    assert response.text == "Internal Server Error"


def test_fixture_mode_returns_every_provider_without_calling_them(monkeypatch):
    monkeypatch.setenv("AI_PROVIDER_MODE", "fixture")
    response = TestClient(app).post("/api/v1/chat", headers=auth(), json={"message": "hello", "locale": "en-US"})

    assert response.status_code == 200
    results = response.json()["results"]
    assert [item["provider"] for item in results] == ["anthropic", "openai", "gemini", "xai", "openrouter"]
    assert all(item["error"] is None and "fixture reply" in item["message"] for item in results)


def test_agent_chat_requires_a_verified_token(monkeypatch):
    monkeypatch.setenv("AI_PROVIDER_MODE", "fixture")
    client = TestClient(app)
    assert client.post("/api/v1/agent/chat", json={"message": "balance?"}).status_code == 401
    forged = jwt.encode(
        {"userId": 7, "iss": "banking-user-service", "aud": "banking-api", "exp": int(time.time()) + 300},
        "wrong-secret-wrong-secret-wrong-secret",
        algorithm="HS256",
    )
    assert (
        client.post("/api/v1/agent/chat", headers={"Authorization": f"Bearer {forged}"}, json={"message": "hi"}).status_code
        == 401
    )
    assert client.post("/api/v1/agent/chat", json={"message": "balance?", "authToken": "not-a-jwt"}).status_code == 401


def test_agent_chat_rejects_non_uuid_claim(monkeypatch):
    monkeypatch.setenv("AI_PROVIDER_MODE", "fixture")
    response = TestClient(app).post(
        "/api/v1/agent/chat",
        headers=auth(),
        json={"message": "hi", "conversationClaim": "../../etc/passwd"},
    )
    assert response.status_code == 400


def test_agent_chat_passes_verified_user_to_workflow(monkeypatch):
    import temporal.client as temporal_client

    seen = {}

    async def fake_start(inp, wait=True):
        seen["inp"] = inp
        return {"workflowId": "banking-agent-x", "reply": "ok"}

    monkeypatch.setattr(temporal_client, "start_banking_agent", fake_start)
    response = TestClient(app).post("/api/v1/agent/chat", headers=auth(), json={"message": "hi"})
    assert response.status_code == 200
    assert seen["inp"].user_id == "7"
    assert seen["inp"].auth_token.count(".") == 2


def test_agent_chat_rejects_token_for_another_audience(monkeypatch):
    monkeypatch.setenv("AI_PROVIDER_MODE", "fixture")
    token = jwt.encode(
        {"userId": 7, "iss": "banking-user-service", "aud": "other", "exp": int(time.time()) + 300},
        SECRET,
        algorithm="HS256",
    )
    response = TestClient(app).post("/api/v1/agent/chat", headers={"Authorization": f"Bearer {token}"}, json={"message": "hi"})
    assert response.status_code == 401
