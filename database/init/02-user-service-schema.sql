-- The .NET user-service does not run schema migrations on startup (unlike the
-- Flyway-based Java services), so for local docker-compose its table must be
-- created at database init time. Mirrors backend/user-service/Models/User.cs.
SET search_path TO user_service;

CREATE TABLE IF NOT EXISTS users (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(50)  UNIQUE NOT NULL,
    email         VARCHAR(100) UNIQUE NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    roles         VARCHAR(100) DEFAULT 'USER',
    created_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    last_login_at TIMESTAMPTZ
);
ALTER TABLE users ADD COLUMN IF NOT EXISTS last_login_at TIMESTAMPTZ;

ALTER TABLE users ADD COLUMN IF NOT EXISTS legal_name VARCHAR(80);
ALTER TABLE users ADD COLUMN IF NOT EXISTS phone VARCHAR(16);
ALTER TABLE users ADD COLUMN IF NOT EXISTS address_line1 VARCHAR(100);
ALTER TABLE users ADD COLUMN IF NOT EXISTS locality VARCHAR(80);
ALTER TABLE users ADD COLUMN IF NOT EXISTS region VARCHAR(40);
ALTER TABLE users ADD COLUMN IF NOT EXISTS postal_code VARCHAR(10);
ALTER TABLE users ADD COLUMN IF NOT EXISTS country CHAR(2);

-- Refresh tokens (SHA-256 hashes only); mirrors backend/user-service/Models/RefreshToken.cs
-- and database/migrations/user-service/V3__Create_refresh_tokens.sql.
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

-- The service connects as user_service_user; grant it the table + identity sequence
-- created above (these are owned by the init superuser, so explicit grants are needed).
GRANT ALL PRIVILEGES ON ALL TABLES    IN SCHEMA user_service TO user_service_user;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA user_service TO user_service_user;
