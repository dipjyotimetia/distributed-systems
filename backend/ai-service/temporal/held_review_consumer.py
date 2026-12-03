"""Kafka consumer that starts heldTransferReviewV1 for HELD transaction events.

Runs inside the ai-worker process when ``AI_HELD_REVIEW_ENABLED=true``. Records on
``transaction-events`` are Confluent wire-format Avro (magic byte 0, 4-byte schema
id, body) unless ``KAFKA_VALUE_FORMAT=json``. The checked-in avsc is used as the
writer/reader schema; the schema id is not resolved against the registry, so the
copy in ``temporal/avro`` must stay identical to ``contracts/avro`` (a test checks).

SASL: PLAIN/SCRAM via KAFKA_SASL_MECHANISM / KAFKA_SASL_USERNAME / KAFKA_SASL_PASSWORD
(the same variables notification-service reads); no TLS options.
"""

from __future__ import annotations

import asyncio
import io
import json
import logging
import os
from pathlib import Path
from typing import Any

import fastavro
from temporalio.client import Client
from temporalio.common import WorkflowIDReusePolicy
from temporalio.exceptions import WorkflowAlreadyStartedError

from temporal import TASK_QUEUE
from temporal.held_review_workflow import HELD_REVIEW_WORKFLOW, HeldReviewInput

logger = logging.getLogger("ai-worker.held-review")

TOPIC = "transaction-events"
GROUP_ID = "ai-held-review"
SCHEMA_PATH = Path(__file__).resolve().parent / "avro" / "transaction-event.avsc"

_schema: Any = None


class PoisonRecord(Exception):
    """A record that can never be processed; it is logged and skipped."""


def _reader_schema() -> Any:
    global _schema
    if _schema is None:
        _schema = fastavro.parse_schema(json.loads(SCHEMA_PATH.read_text()))
    return _schema


def decode_event(value: bytes | None, value_format: str = "avro") -> dict[str, Any]:
    if not value:
        raise PoisonRecord("empty value")
    try:
        if value_format.lower() == "json":
            event = json.loads(value)
        else:
            if len(value) < 5 or value[0] != 0:
                raise PoisonRecord("missing Confluent wire-format header")
            event = fastavro.schemaless_reader(io.BytesIO(value[5:]), _reader_schema())
    except PoisonRecord:
        raise
    except Exception as exc:  # malformed avro/json
        raise PoisonRecord(f"undecodable record: {exc}") from exc
    if not isinstance(event, dict):
        raise PoisonRecord("record is not an object")
    return event


async def start_review(client: Client, event: dict[str, Any]) -> bool:
    """Start the workflow for a HELD event. Returns True if a start was attempted."""
    if event.get("status") != "HELD":
        return False
    txn_id = event.get("transaction_id")
    if txn_id is None:
        raise PoisonRecord("HELD event without transaction_id")
    try:
        await client.start_workflow(
            HELD_REVIEW_WORKFLOW,
            HeldReviewInput(transaction_id=int(txn_id)),
            id=f"held-review-{int(txn_id)}",
            task_queue=TASK_QUEUE,
            id_reuse_policy=WorkflowIDReusePolicy.REJECT_DUPLICATE,
        )
    except WorkflowAlreadyStartedError:
        logger.info("held review for transaction %s already started", txn_id)
    return True


async def handle_record(client: Client, value: bytes | None, value_format: str) -> None:
    """Decode and act on one record. Poison records are logged and swallowed.

    Any other exception propagates so the caller does not commit the offset.
    """
    try:
        event = decode_event(value, value_format)
        await start_review(client, event)
    except PoisonRecord as exc:
        logger.warning("skipping poison record: %s", exc)


def _consumer_kwargs() -> dict[str, Any]:
    kwargs: dict[str, Any] = {
        "bootstrap_servers": os.environ.get("KAFKA_BOOTSTRAP_SERVERS")
        or os.environ.get("KAFKA_BROKERS", "redpanda:9092"),
        "group_id": GROUP_ID,
        "enable_auto_commit": False,
        "auto_offset_reset": "earliest",
    }
    mechanism = os.environ.get("KAFKA_SASL_MECHANISM", "")
    if mechanism:
        kwargs.update(
            security_protocol="SASL_PLAINTEXT",
            sasl_mechanism=mechanism,
            sasl_plain_username=os.environ.get("KAFKA_SASL_USERNAME", ""),
            sasl_plain_password=os.environ.get("KAFKA_SASL_PASSWORD", ""),
        )
    return kwargs


async def run_consumer(client: Client, consumer_factory: Any = None, max_backoff: float = 30.0) -> None:
    """Consume forever. Offsets are committed only after the start succeeded."""
    if consumer_factory is None:
        from aiokafka import AIOKafkaConsumer

        def consumer_factory() -> Any:
            return AIOKafkaConsumer(TOPIC, **_consumer_kwargs())

    value_format = os.environ.get("KAFKA_VALUE_FORMAT", "avro")
    backoff = 1.0
    while True:
        consumer = consumer_factory()
        try:
            await consumer.start()
            logger.info("held-review consumer started on %s (format=%s)", TOPIC, value_format)
            async for msg in consumer:
                while True:
                    try:
                        await handle_record(client, msg.value, value_format)
                        break
                    except asyncio.CancelledError:
                        raise
                    except Exception:
                        logger.exception("failed to start held review at offset %s; retrying", msg.offset)
                        await asyncio.sleep(backoff)
                        backoff = min(backoff * 2, max_backoff)
                backoff = 1.0
                await consumer.commit()
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("held-review consumer failed; restarting")
            await asyncio.sleep(backoff)
            backoff = min(backoff * 2, max_backoff)
        finally:
            try:
                await consumer.stop()
            except Exception:  # pragma: no cover - best effort
                pass


def held_review_enabled() -> bool:
    return os.environ.get("AI_HELD_REVIEW_ENABLED", "false").strip().lower() == "true"


def start_held_review_consumer(client: Client) -> "asyncio.Task[None] | None":
    if not held_review_enabled():
        return None
    return asyncio.create_task(run_consumer(client), name="held-review-consumer")
