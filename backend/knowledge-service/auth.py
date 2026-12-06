"""JWT and internal-token auth helpers."""

from __future__ import annotations

import hmac
import os
from typing import Annotated

import jwt
from fastapi import Depends, Header, HTTPException, status


MIN_INTERNAL_TOKEN_BYTES = 32


def _required(name: str) -> str:
    """Secrets have no fallback: the service refuses to start without them."""
    value = os.environ.get(name, "")
    if not value:
        raise RuntimeError(f"{name} must be set (no default)")
    return value


JWT_SECRET = _required("JWT_SECRET")
# user-service issues tokens with iss/aud (JWT_ISSUER / JWT_AUDIENCE there); these must match.
JWT_AUDIENCE = os.environ.get("JWT_AUDIENCE", "banking-api")
JWT_ISSUER = os.environ.get("JWT_ISSUER", "banking-user-service")
INTERNAL_TOKEN = _required("KNOWLEDGE_INTERNAL_TOKEN")
if len(INTERNAL_TOKEN.encode("utf-8")) < MIN_INTERNAL_TOKEN_BYTES:
    raise RuntimeError(
        f"KNOWLEDGE_INTERNAL_TOKEN must be at least {MIN_INTERNAL_TOKEN_BYTES} bytes"
    )


class Principal:
    def __init__(self, user_id: int | None, internal: bool = False):
        self.user_id = user_id
        self.internal = internal


def _parse_bearer(authorization: str | None) -> int:
    if not authorization or not authorization.lower().startswith("bearer "):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Missing bearer token")
    token = authorization.split(" ", 1)[1].strip()
    try:
        claims = jwt.decode(
            token,
            JWT_SECRET,
            algorithms=["HS256"],
            audience=JWT_AUDIENCE,
            issuer=JWT_ISSUER,
            options={"require": ["exp", "aud", "iss"]},
        )
    except jwt.PyJWTError as exc:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid token") from exc
    user_id = claims.get("userId")
    if user_id is None:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Token missing userId")
    return int(user_id)


def require_user(
    authorization: Annotated[str | None, Header()] = None,
) -> Principal:
    return Principal(user_id=_parse_bearer(authorization), internal=False)


def require_user_or_internal(
    authorization: Annotated[str | None, Header()] = None,
    x_internal_token: Annotated[str | None, Header(alias="X-Internal-Token")] = None,
) -> Principal:
    if x_internal_token and hmac.compare_digest(
        x_internal_token.encode("utf-8"), INTERNAL_TOKEN.encode("utf-8")
    ):
        return Principal(user_id=None, internal=True)
    return Principal(user_id=_parse_bearer(authorization), internal=False)


UserPrincipal = Annotated[Principal, Depends(require_user)]
UserOrInternal = Annotated[Principal, Depends(require_user_or_internal)]
