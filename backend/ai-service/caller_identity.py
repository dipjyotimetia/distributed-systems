"""Caller identity from the customer's bearer JWT (HS256, same secret as every other service).

ai-service is reached directly by the frontend's server routes (not through api-gateway), so it
verifies the token itself. The `userId` claim names the caller. Without JWT_SECRET the token cannot
be verified, so identity is only derived in fixture mode (tests and local demos).
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import time


def _b64url_decode(part: str) -> bytes:
    return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4))


def bearer_token(authorization: str | None) -> str:
    value = (authorization or "").strip()
    if value.lower().startswith("bearer "):
        return value[7:].strip()
    return value


def user_id_from_token(token: str) -> str | None:
    """Verified `userId` claim of an HS256 token, or None when absent/invalid/expired."""
    parts = token.split(".")
    if len(parts) != 3:
        return None
    try:
        header = json.loads(_b64url_decode(parts[0]))
        claims = json.loads(_b64url_decode(parts[1]))
        signature = _b64url_decode(parts[2])
    except (ValueError, UnicodeDecodeError):
        return None
    if not isinstance(header, dict) or header.get("alg") != "HS256" or not isinstance(claims, dict):
        return None

    secrets = [s for s in (os.environ.get("JWT_SECRET", ""), os.environ.get("JWT_SECRET_PREVIOUS", "")) if s]
    if secrets:
        signing_input = f"{parts[0]}.{parts[1]}".encode("ascii", "ignore")
        if not any(
            hmac.compare_digest(hmac.new(s.encode("utf-8"), signing_input, hashlib.sha256).digest(), signature)
            for s in secrets
        ):
            return None
    elif os.environ.get("AI_PROVIDER_MODE", "live") != "fixture":
        return None

    exp = claims.get("exp")
    if isinstance(exp, (int, float)) and exp < time.time():
        return None
    user_id = claims.get("userId")
    if isinstance(user_id, bool) or not isinstance(user_id, (int, str)):
        return None
    text = str(user_id).strip()
    return text if text.isascii() and text.isdigit() else None


def user_id_from_authorization(authorization: str | None) -> str | None:
    token = bearer_token(authorization)
    return user_id_from_token(token) if token else None
