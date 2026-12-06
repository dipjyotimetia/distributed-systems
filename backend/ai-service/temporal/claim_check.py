"""Claim-check helpers: keep large payloads out of Temporal Event History.

Claims are files under CLAIM_CHECK_DIR (default /tmp/ai-claim-check), local to one worker. With more
than one worker replica the directory must be shared storage (a shared volume), or a claim written
by one replica is "not found" on another.

A claim key is a UUID (validated before it touches the filesystem) and is stored with its owner
(the customer's userId, or None for operator flows such as dispute research). Loading checks the
owner. A missing, malformed or foreign claim fails with a non-retryable ApplicationError: retrying
cannot make it appear.
"""

from __future__ import annotations

import json
import os
import uuid
from pathlib import Path
from typing import Any

from temporalio import activity
from temporalio.exceptions import ApplicationError

CLAIM_CHECK_DIR = Path(os.environ.get("CLAIM_CHECK_DIR", "/tmp/ai-claim-check"))
CLAIM_CHECK_THRESHOLD = int(os.environ.get("CLAIM_CHECK_THRESHOLD_BYTES", "2048"))

CLAIM_NOT_FOUND = "ClaimNotFound"
_FORMAT = 2


def _ensure_dir() -> Path:
    CLAIM_CHECK_DIR.mkdir(parents=True, exist_ok=True)
    return CLAIM_CHECK_DIR


def _not_found(key: object) -> ApplicationError:
    # One message for missing, malformed and foreign claims: no oracle for other users' keys.
    return ApplicationError(f"claim check key not found: {str(key)[:64]}", type=CLAIM_NOT_FOUND, non_retryable=True)


def is_valid_key(key: object) -> bool:
    if not isinstance(key, str):
        return False
    try:
        return str(uuid.UUID(key)) == key.lower() and len(key) == 36
    except ValueError:
        return False


def _path(key: str) -> Path:
    if not is_valid_key(key):
        raise _not_found(key)
    return _ensure_dir() / f"{str(uuid.UUID(key))}.json"


def should_offload(payload: Any) -> bool:
    encoded = json.dumps(payload, default=str)
    return len(encoded.encode("utf-8")) >= CLAIM_CHECK_THRESHOLD


def put_sync(payload: Any, owner: str | None = None) -> str:
    key = str(uuid.uuid4())
    record = {"format": _FORMAT, "owner": owner, "payload": payload}
    _path(key).write_text(json.dumps(record, default=str), encoding="utf-8")
    return key


def get_sync(key: Any, owner: str | None = None) -> Any:
    path = _path(key)
    if not path.exists():
        raise _not_found(key)
    record = json.loads(path.read_text(encoding="utf-8"))
    # Records without an owner field predate ownership and are never served.
    if not isinstance(record, dict) or record.get("format") != _FORMAT:
        raise _not_found(key)
    if record.get("owner") != owner:
        raise _not_found(key)
    return record["payload"]


@activity.defn(name="claimCheckPut")
async def claim_check_put(payload: Any, owner: str | None = None) -> str:
    """Store a payload for `owner` and return a claim key."""
    return put_sync(payload, owner)


@activity.defn(name="claimCheckGet")
async def claim_check_get(key: Any, owner: str | None = None) -> Any:
    """Retrieve a payload by claim key; only its owner may load it."""
    if owner is None:
        # Conversation claims are always loaded on behalf of a customer.
        raise _not_found(key)
    return get_sync(key, owner)
