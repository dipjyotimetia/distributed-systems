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


def verified_claims(token: str, now: float | None = None) -> dict | None:
    """Claims of an HS256 token signed with JWT_SECRET (or JWT_SECRET_PREVIOUS), else None.

    `exp` is required and must be in the future. Without any configured secret nothing verifies,
    except in fixture mode (tests and local demos), where the signature is not checked; every
    downstream service still verifies the same token before acting on it.
    """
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

    # user-service issues tokens for aud JWT_AUDIENCE (default banking-api) and iss JWT_ISSUER
    # (default banking-user-service); a token minted for another audience is not ours to accept.
    aud = claims.get("aud")
    audiences = aud if isinstance(aud, list) else [aud]
    if os.environ.get("JWT_AUDIENCE", "banking-api") not in audiences:
        return None
    if claims.get("iss") != os.environ.get("JWT_ISSUER", "banking-user-service"):
        return None

    exp = claims.get("exp")
    if isinstance(exp, bool) or not isinstance(exp, (int, float)):
        return None
    if exp <= (now if now is not None else time.time()):
        return None
    return claims


def has_role(claims: dict, role: str) -> bool:
    """`roles` is a comma-separated string (user-service) or a list; a ROLE_ prefix is ignored."""
    roles = claims.get("roles")
    if isinstance(roles, str):
        parts = roles.split(",")
    elif isinstance(roles, list):
        parts = [str(r) for r in roles]
    else:
        return False
    return any(p.strip().removeprefix("ROLE_").upper() == role.upper() for p in parts)


def user_id_from_token(token: str) -> str | None:
    """Verified `userId` claim, or None when absent/invalid/expired."""
    claims = verified_claims(token)
    if claims is None:
        return None
    user_id = claims.get("userId")
    if isinstance(user_id, bool) or not isinstance(user_id, (int, str)):
        return None
    text = str(user_id).strip()
    return text if text.isascii() and text.isdigit() else None


def user_id_from_authorization(authorization: str | None) -> str | None:
    token = bearer_token(authorization)
    return user_id_from_token(token) if token else None
