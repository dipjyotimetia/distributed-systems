"""AES-GCM payload codec: keeps customer JWTs and conversation text out of plaintext Temporal history.

Workflow inputs (AgentInput.auth_token, AgentPaymentInput.auth_token), activity payloads
(executeTool's auth_token) and signal bodies all carry customer bearer tokens. The codec encrypts
every payload the client or worker writes. Both sides must use the same key.

TEMPORAL_PAYLOAD_KEY is required (no default, in every mode): base64 of exactly 32 bytes, e.g.
`python -c "import os,base64;print(base64.b64encode(os.urandom(32)).decode())"`.
TEMPORAL_PAYLOAD_KEY_ID (default "k1") names the key in payload metadata for rotation, and
TEMPORAL_PAYLOAD_KEY_PREVIOUS (+ TEMPORAL_PAYLOAD_KEY_PREVIOUS_ID) still decrypts old payloads.

Payloads without the encrypted encoding pass through decode unchanged, so histories written before
the codec (and workflows started by other services, e.g. disputes-service starting
disputeResearchV1) stay readable and replayable.
"""

from __future__ import annotations

import base64
import binascii
import dataclasses
import os
from collections.abc import Sequence

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from temporalio.api.common.v1 import Payload
from temporalio.converter import DataConverter, PayloadCodec

ENCODING = b"binary/encrypted"
_KEY_ID_META = "encryption-key-id"
_NONCE_BYTES = 12


class PayloadKeyError(RuntimeError):
    pass


def _decode_key(name: str, value: str) -> bytes:
    try:
        key = base64.b64decode(value, validate=True)
    except (binascii.Error, ValueError) as exc:
        raise PayloadKeyError(f"{name} must be base64") from exc
    if len(key) != 32:
        raise PayloadKeyError(f"{name} must decode to exactly 32 bytes (AES-256)")
    return key


class EncryptionCodec(PayloadCodec):
    def __init__(self, key: bytes, key_id: str = "k1", previous: dict[str, bytes] | None = None):
        self._key_id = key_id
        self._encrypt = AESGCM(key)
        self._keys: dict[str, AESGCM] = {key_id: self._encrypt}
        for kid, k in (previous or {}).items():
            self._keys.setdefault(kid, AESGCM(k))

    async def encode(self, payloads: Sequence[Payload]) -> list[Payload]:
        out = []
        for p in payloads:
            nonce = os.urandom(_NONCE_BYTES)
            sealed = self._encrypt.encrypt(nonce, p.SerializeToString(), self._key_id.encode())
            out.append(
                Payload(
                    metadata={"encoding": ENCODING, _KEY_ID_META: self._key_id.encode()},
                    data=nonce + sealed,
                )
            )
        return out

    async def decode(self, payloads: Sequence[Payload]) -> list[Payload]:
        out = []
        for p in payloads:
            if p.metadata.get("encoding") != ENCODING:
                out.append(p)
                continue
            key_id = p.metadata.get(_KEY_ID_META, b"").decode()
            aes = self._keys.get(key_id)
            if aes is None:
                raise PayloadKeyError(f"no key configured for payload key id {key_id!r}")
            plain = aes.decrypt(p.data[:_NONCE_BYTES], p.data[_NONCE_BYTES:], key_id.encode())
            decoded = Payload()
            decoded.ParseFromString(plain)
            out.append(decoded)
        return out


def codec_from_env() -> EncryptionCodec:
    raw = os.environ.get("TEMPORAL_PAYLOAD_KEY", "").strip()
    if not raw:
        raise PayloadKeyError("TEMPORAL_PAYLOAD_KEY must be set (base64, 32 bytes); there is no default")
    key_id = os.environ.get("TEMPORAL_PAYLOAD_KEY_ID", "k1").strip() or "k1"
    previous: dict[str, bytes] = {}
    prev_raw = os.environ.get("TEMPORAL_PAYLOAD_KEY_PREVIOUS", "").strip()
    if prev_raw:
        prev_id = os.environ.get("TEMPORAL_PAYLOAD_KEY_PREVIOUS_ID", "").strip()
        if not prev_id or prev_id == key_id:
            raise PayloadKeyError("TEMPORAL_PAYLOAD_KEY_PREVIOUS_ID must be set and differ from the current key id")
        previous[prev_id] = _decode_key("TEMPORAL_PAYLOAD_KEY_PREVIOUS", prev_raw)
    return EncryptionCodec(_decode_key("TEMPORAL_PAYLOAD_KEY", raw), key_id, previous)


def data_converter(codec: PayloadCodec | None = None) -> DataConverter:
    """Default converter plus the encryption codec. Raises when the key is not configured."""
    return dataclasses.replace(DataConverter.default, payload_codec=codec or codec_from_env())
