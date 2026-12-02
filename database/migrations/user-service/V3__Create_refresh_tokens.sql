-- User Service Migration V3
-- Refresh tokens for short-lived access tokens, plus the failed-login log for the per-account throttle. Only the SHA-256 (hex) of the opaque token
-- is stored. A family is one login; rotating a token marks it used and inserts a successor in
-- the same family, and presenting a used token again revokes the family.
-- Mirrors backend/user-service/Models/RefreshToken.cs; the service also creates this table
-- idempotently at startup (Program.cs).

SET search_path TO user_service;

CREATE TABLE IF NOT EXISTS refresh_tokens (
    id                BIGSERIAL PRIMARY KEY,
    user_id           BIGINT      NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    family_id         UUID        NOT NULL,
    family_created_at TIMESTAMPTZ NOT NULL,
    token_hash        VARCHAR(64) NOT NULL UNIQUE,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at        TIMESTAMPTZ NOT NULL,
    used_at           TIMESTAMPTZ,
    replaced_by_id    BIGINT,
    revoked_at        TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_refresh_tokens_family ON refresh_tokens (family_id);
CREATE INDEX IF NOT EXISTS idx_refresh_tokens_user ON refresh_tokens (user_id);

-- Failed logins per submitted username or email (per-account throttle, independent of IP).
CREATE TABLE IF NOT EXISTS login_failures (
    id           BIGSERIAL PRIMARY KEY,
    login_key    VARCHAR(100) NOT NULL,
    attempted_at TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_login_failures_key ON login_failures (login_key, attempted_at);
