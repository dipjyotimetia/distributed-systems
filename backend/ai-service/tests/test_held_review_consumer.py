import io
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

import fastavro
import pytest
from temporalio.common import WorkflowIDReusePolicy
from temporalio.exceptions import WorkflowAlreadyStartedError

from temporal import held_review_consumer as hc
from temporal.held_review_consumer import PoisonRecord, decode_event, handle_record, run_consumer

EVENT = {
    "transaction_id": 42,
    "account_id": 1,
    "user_id": 9,
    "amount": 25000.0,
    "transaction_type": "TRANSFER",
    "status": "HELD",
    "timestamp": "2026-01-01T00:00:00Z",
    "currency": None,
    "credit_amount": None,
    "credit_currency": None,
    "fx_rate": None,
    "fx_quote_id": None,
}


def avro_bytes(event, schema_id=7):
    buf = io.BytesIO()
    buf.write(b"\x00" + schema_id.to_bytes(4, "big"))
    fastavro.schemaless_writer(buf, hc._reader_schema(), event)
    return buf.getvalue()


def client_mock(side_effect=None):
    client = SimpleNamespace(start_workflow=AsyncMock(side_effect=side_effect))
    return client


def test_decode_avro_wire_format():
    assert decode_event(avro_bytes(EVENT), "avro")["transaction_id"] == 42


def test_decode_json_mode():
    assert decode_event(json.dumps(EVENT).encode(), "json")["status"] == "HELD"


@pytest.mark.parametrize("value", [None, b"", b"\x01\x00\x00\x00\x07abc", b"\x00\x00\x00", b"\x00\x00\x00\x00\x07\xff\xff"])
def test_decode_poison_avro(value):
    with pytest.raises(PoisonRecord):
        decode_event(value, "avro")


def test_decode_poison_json():
    with pytest.raises(PoisonRecord):
        decode_event(b"{not json", "json")


async def test_held_starts_workflow_with_deterministic_id():
    client = client_mock()
    await handle_record(client, avro_bytes(EVENT), "avro")
    args, kwargs = client.start_workflow.call_args
    assert args[0] == "heldTransferReviewV1"
    assert args[1].transaction_id == 42
    assert kwargs["id"] == "held-review-42"
    assert kwargs["id_reuse_policy"] == WorkflowIDReusePolicy.REJECT_DUPLICATE


async def test_non_held_is_ignored():
    client = client_mock()
    await handle_record(client, avro_bytes({**EVENT, "status": "COMPLETED"}), "avro")
    client.start_workflow.assert_not_called()


async def test_poison_is_swallowed():
    client = client_mock()
    await handle_record(client, b"garbage", "avro")
    client.start_workflow.assert_not_called()


async def test_already_started_is_success():
    err = WorkflowAlreadyStartedError("held-review-42", "heldTransferReviewV1")
    client = client_mock(side_effect=err)
    await handle_record(client, avro_bytes(EVENT), "avro")  # must not raise
    client.start_workflow.assert_awaited_once()


async def test_other_start_errors_propagate():
    client = client_mock(side_effect=RuntimeError("temporal down"))
    with pytest.raises(RuntimeError):
        await handle_record(client, avro_bytes(EVENT), "avro")


class FakeConsumer:
    def __init__(self, values):
        self.values = values
        self.commits = 0
        self.stopped = False

    async def start(self):
        pass

    async def stop(self):
        self.stopped = True

    async def commit(self):
        self.commits += 1

    def __aiter__(self):
        async def gen():
            for i, v in enumerate(self.values):
                yield SimpleNamespace(value=v, offset=i)
            raise KeyboardInterrupt  # end the loop deterministically (BaseException)

        return gen()


async def test_run_consumer_commits_after_start_and_after_poison(monkeypatch):
    monkeypatch.setenv("KAFKA_VALUE_FORMAT", "avro")
    calls = []
    attempts = {"n": 0}

    async def start_workflow(*a, **k):
        attempts["n"] += 1
        if attempts["n"] == 1:
            raise RuntimeError("transient")
        calls.append(k["id"])

    client = SimpleNamespace(start_workflow=start_workflow)
    consumer = FakeConsumer([avro_bytes(EVENT), b"poison", avro_bytes({**EVENT, "status": "COMPLETED"})])
    with pytest.raises(KeyboardInterrupt):
        await run_consumer(client, consumer_factory=lambda: consumer, max_backoff=0.01)
    assert calls == ["held-review-42"]  # retried after the transient failure
    assert attempts["n"] == 2
    assert consumer.commits == 3  # every record committed once, only after handling
    assert consumer.stopped


def test_start_consumer_disabled_by_default(monkeypatch):
    monkeypatch.delenv("AI_HELD_REVIEW_ENABLED", raising=False)
    assert hc.start_held_review_consumer(object()) is None
