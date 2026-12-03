"""Short-lived internal token the ai-worker presents to transactions-service.

Spec: docs/specs/ai-agents/design.md section 2.1. HS256, ``iss=ai-worker``,
``aud=ai-review-internal``, ``roles=["AI_REVIEWER"]``. transactions-service only
accepts it for the held-review context read and the AI review write.
"""

from __future__ import annotations

import os
import time

import jwt

ISSUER = "ai-worker"
AUDIENCE = "ai-review-internal"
ROLE = "AI_REVIEWER"
LIFETIME_SECONDS = 60
MIN_SECRET_BYTES = 32


class ReviewerTokenError(RuntimeError):
    """Raised when the reviewer secret is missing or too weak."""


def mint_reviewer_token(now: float | None = None) -> str:
    secret = os.environ.get("AI_REVIEWER_INTERNAL_SECRET", "")
    if len(secret.encode("utf-8")) < MIN_SECRET_BYTES:
        raise ReviewerTokenError(
            f"AI_REVIEWER_INTERNAL_SECRET must be set and at least {MIN_SECRET_BYTES} bytes"
        )
    iat = int(time.time() if now is None else now)
    claims = {
        "iss": ISSUER,
        "aud": AUDIENCE,
        "sub": "ai-worker",
        "roles": [ROLE],
        "iat": iat,
        "exp": iat + LIFETIME_SECONDS,
    }
    return jwt.encode(claims, secret, algorithm="HS256")
