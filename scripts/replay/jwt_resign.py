#!/usr/bin/env python3
"""Re-sign REDACTED JWTs in a request suite Authorization header."""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import sys
import time

from mint_jwt import AUDIENCE, ISSUER


def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _b64url_json(obj) -> str:
    return _b64url(json.dumps(obj, separators=(",", ":"), sort_keys=False).encode())


def key_id(key: str) -> str:
    """Matches JwtUtil.keyId (gateway) and JwtTokenService.KeyId (user-service)."""
    return "k" + hmac.new(key.encode(), b"jwt-kid", hashlib.sha256).hexdigest()[:8]


def resign(token: str, key: str) -> str:
    parts = token.split(".")
    if len(parts) != 3:
        return token
    header_b64, payload_b64, sig = parts
    # Only rewrite suite placeholders. Leave intentionally invalid tokens alone
    # (e.g. "invalid.expired.token") so 401 cases stay negative tests.
    if sig != "REDACTED":
        return token
    try:
        pad = "=" * (-len(payload_b64) % 4)
        payload = json.loads(base64.urlsafe_b64decode(payload_b64 + pad))
    except Exception:
        return token
    now = int(time.time())
    payload["iat"] = now
    payload["exp"] = now + 3600
    # Recorded tokens may predate the issuer/audience checks. Keep a recorded value (a suite
    # may test a wrong one) and add user-service's claims where they are missing.
    payload.setdefault("iss", ISSUER)
    payload.setdefault("aud", AUDIENCE)
    # The captured header may carry the kid of the key it was recorded with. Recompute it for
    # the replay key the same way user-service and the gateway do, so it names the signing key.
    # A suite header without a kid stays without one (the gateway tries its keys in turn).
    try:
        header = json.loads(base64.urlsafe_b64decode(header_b64 + "=" * (-len(header_b64) % 4)))
    except Exception:
        return token
    if "kid" in header:
        header["kid"] = key_id(key)
        header_b64 = _b64url_json(header)
    signing_input = f"{header_b64}.{_b64url_json(payload)}".encode()
    new_sig = hmac.new(key.encode(), signing_input, hashlib.sha256).digest()
    return f"{header_b64}.{_b64url_json(payload)}.{_b64url(new_sig)}"



def main():
    if len(sys.argv) != 3:
        print("usage: jwt_resign.py <requests.json> <out.json>", file=sys.stderr)
        return 2
    key = os.environ.get("REPLAY_JWT_SECRET")
    if not key:
        print("error: REPLAY_JWT_SECRET is required", file=sys.stderr)
        return 1
    suite = json.loads(open(sys.argv[1], encoding="utf-8").read())
    for req in suite:
        headers = req.get("headers") or {}
        auth = headers.get("Authorization")
        if not auth:
            continue
        if auth.lower().startswith("bearer "):
            token = auth.split(" ", 1)[1]
            headers["Authorization"] = f"Bearer {resign(token, key)}"
        req["headers"] = headers
    open(sys.argv[2], "w", encoding="utf-8").write(json.dumps(suite, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
