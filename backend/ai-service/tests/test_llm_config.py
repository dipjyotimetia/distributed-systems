"""Provider/model/budget resolution and problem reporting for the LLM activity."""

import pytest
from temporalio.exceptions import ApplicationError

from temporal.llm import PROVIDER_MODELS, resolve_max_tokens, resolve_target
from temporal.models import LlmMessage, LlmRequest
from temporal.structured import parse_problems


def _req(**kwargs) -> LlmRequest:
    return LlmRequest(messages=[LlmMessage(role="user", content="hi")], **kwargs)


@pytest.fixture(autouse=True)
def _clean_env(monkeypatch):
    for name in ("AI_LLM_PROVIDER", "AI_LLM_MODEL", "AI_LLM_MAX_TOKENS"):
        monkeypatch.delenv(name, raising=False)


def test_default_provider_is_openai():
    assert resolve_target(_req()) == ("openai", PROVIDER_MODELS["openai"])


def test_env_selects_provider_and_its_model(monkeypatch):
    monkeypatch.setenv("AI_LLM_PROVIDER", "anthropic")
    assert resolve_target(_req()) == ("anthropic", "anthropic/claude-sonnet-5-5")


def test_env_model_override(monkeypatch):
    monkeypatch.setenv("AI_LLM_PROVIDER", "anthropic")
    monkeypatch.setenv("AI_LLM_MODEL", "anthropic/claude-opus-5-5")
    assert resolve_target(_req()) == ("anthropic", "anthropic/claude-opus-5-5")


def test_request_fields_win_over_env(monkeypatch):
    monkeypatch.setenv("AI_LLM_PROVIDER", "anthropic")
    assert resolve_target(_req(provider="gemini", model="gemini/x")) == ("gemini", "gemini/x")


def test_unknown_provider_is_non_retryable(monkeypatch):
    monkeypatch.setenv("AI_LLM_PROVIDER", "nope")
    with pytest.raises(ApplicationError) as err:
        resolve_target(_req())
    assert err.value.non_retryable


def test_max_tokens_override(monkeypatch):
    assert resolve_max_tokens(_req(max_tokens=1024)) == 1024
    monkeypatch.setenv("AI_LLM_MAX_TOKENS", "8192")
    assert resolve_max_tokens(_req(max_tokens=1024)) == 8192
    monkeypatch.setenv("AI_LLM_MAX_TOKENS", "lots")
    with pytest.raises(ApplicationError):
        resolve_max_tokens(_req())


def test_parse_problems():
    assert parse_problems('{"problems": ["  missing   ledger ", "", "kyc 503"]}') == ["missing ledger", "kyc 503"]
    assert parse_problems({"problems": [str(i) for i in range(9)]}) == ["0", "1", "2", "3", "4"]
    assert parse_problems("not json") == []
    assert parse_problems('{"problems": "one"}') == []
    assert parse_problems(None) == []
