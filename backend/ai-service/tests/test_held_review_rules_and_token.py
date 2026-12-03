import time
from pathlib import Path

import jwt
import pytest

from temporal.held_review_rules import evaluate, template_summary
from temporal.reviewer_token import ReviewerTokenError, mint_reviewer_token

SECRET = "x" * 40


def ctx(amount=100, **stats):
    base = {
        "lookbackDays": 90,
        "completedCount": 10,
        "completedTotal": "1000",
        "medianAmount": "100",
        "maxAmount": "400",
        "heldCount": 0,
        "cancelledCount": 0,
        "last24hCount": 1,
        "last24hTotal": "100",
        "payeePriorTransfers": 3,
        "accountAgeDays": 200,
    }
    base.update(stats)
    return {"transaction": {"id": 1, "amount": amount, "type": "TRANSFER", "status": "HELD"}, "customerStats": base}


def codes(c):
    return [i["code"] for i in evaluate(c)[0]]


@pytest.mark.parametrize(
    "context,expected_codes,level,rec",
    [
        (ctx(), [], "LOW", "RELEASE"),
        (ctx(amount=300), [], "LOW", "RELEASE"),  # exactly 3x median is not above
        (ctx(amount=301, maxAmount="1000"), ["AMOUNT_ABOVE_HISTORY"], "MEDIUM", "ESCALATE"),
        (ctx(amount=401, medianAmount="300"), ["AMOUNT_ABOVE_HISTORY"], "MEDIUM", "ESCALATE"),  # above max
        (ctx(payeePriorTransfers=0), ["NEW_PAYEE"], "MEDIUM", "ESCALATE"),
        (ctx(last24hCount=4), [], "LOW", "RELEASE"),
        (ctx(last24hCount=5), ["HIGH_VELOCITY"], "MEDIUM", "ESCALATE"),
        (ctx(heldCount=1), [], "LOW", "RELEASE"),
        (ctx(heldCount=1, cancelledCount=1), ["PRIOR_HOLDS"], "MEDIUM", "ESCALATE"),
        (
            ctx(completedCount=0, medianAmount=None, maxAmount=None, payeePriorTransfers=0),
            ["NEW_PAYEE", "NO_HISTORY"],
            "MEDIUM",
            "ESCALATE",
        ),
        (
            ctx(amount=5000, payeePriorTransfers=0, last24hCount=7),
            ["AMOUNT_ABOVE_HISTORY", "NEW_PAYEE", "HIGH_VELOCITY"],
            "HIGH",
            "REJECT",
        ),
        (
            ctx(amount=5000, payeePriorTransfers=0, last24hCount=7, heldCount=2),
            ["AMOUNT_ABOVE_HISTORY", "NEW_PAYEE", "HIGH_VELOCITY", "PRIOR_HOLDS"],
            "HIGH",
            "REJECT",
        ),
    ],
)
def test_indicator_risk_recommendation_table(context, expected_codes, level, rec):
    indicators, got_level, got_rec = evaluate(context)
    assert [i["code"] for i in indicators] == expected_codes
    assert (got_level, got_rec) == (level, rec)
    assert all(1 <= len(i["detail"]) <= 300 for i in indicators)


def test_template_summary_is_bounded_and_mentions_indicators():
    c = ctx(amount=5000, payeePriorTransfers=0)
    indicators, level, rec = evaluate(c)
    text = template_summary(c, indicators, level, rec)
    assert "NEW_PAYEE" in text and level in text and rec in text
    assert 1 <= len(text) <= 2000


def test_token_claims_and_lifetime(monkeypatch):
    monkeypatch.setenv("AI_REVIEWER_INTERNAL_SECRET", SECRET)
    now = int(time.time())
    tok = mint_reviewer_token(now=now)
    claims = jwt.decode(tok, SECRET, algorithms=["HS256"], audience="ai-review-internal", issuer="ai-worker")
    assert claims["roles"] == ["AI_REVIEWER"]
    assert claims["sub"] == "ai-worker"
    assert claims["iat"] == now and claims["exp"] - claims["iat"] == 60
    assert jwt.get_unverified_header(tok)["alg"] == "HS256"


@pytest.mark.parametrize("secret", [None, "", "short-secret", "y" * 31])
def test_token_refuses_missing_or_short_secret(monkeypatch, secret):
    if secret is None:
        monkeypatch.delenv("AI_REVIEWER_INTERNAL_SECRET", raising=False)
    else:
        monkeypatch.setenv("AI_REVIEWER_INTERNAL_SECRET", secret)
    with pytest.raises(ReviewerTokenError):
        mint_reviewer_token()


def test_avsc_copy_is_identical_to_contract():
    root = Path(__file__).resolve().parents[3]
    contract = (root / "contracts" / "avro" / "transaction-event.avsc").read_bytes()
    copy = (Path(__file__).resolve().parents[1] / "temporal" / "avro" / "transaction-event.avsc").read_bytes()
    assert contract == copy
