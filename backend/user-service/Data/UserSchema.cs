namespace UserServiceDotnet.Data;

/// <summary>
/// Idempotent DDL the service runs at startup (and the tests run against a scratch database).
/// Mirrors database/migrations/user-service/V1, V3, V4 and V5 and database/init/02-user-service-schema.sql.
/// </summary>
public static class UserSchema
{
    public const string Ddl = @"
        CREATE TABLE IF NOT EXISTS user_service.users (
            id            BIGSERIAL PRIMARY KEY,
            username      VARCHAR(50)  UNIQUE NOT NULL,
            email         VARCHAR(100) UNIQUE NOT NULL,
            password_hash VARCHAR(255) NOT NULL,
            roles         VARCHAR(50)  NOT NULL DEFAULT 'USER',
            created_at    TIMESTAMP    NOT NULL DEFAULT NOW(),
            updated_at    TIMESTAMP
        );
        -- ADD COLUMN needs table ownership. When database init created the table as another role, this
        -- role cannot alter it: init (fresh volumes) and migration V5 (existing ones) add the column instead.
        DO $$ BEGIN
            IF NOT EXISTS (
                SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'user_service' AND table_name = 'users' AND column_name = 'last_login_at'
            ) THEN
                ALTER TABLE user_service.users ADD COLUMN last_login_at TIMESTAMPTZ;
            END IF;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE WARNING 'user_service.users.last_login_at is missing and this role may not add it; apply database/migrations/user-service/V5__Add_last_login_at.sql as the table owner';
        END $$;

        ALTER TABLE user_service.users ADD COLUMN IF NOT EXISTS legal_name VARCHAR(80);
        ALTER TABLE user_service.users ADD COLUMN IF NOT EXISTS phone VARCHAR(16);
        ALTER TABLE user_service.users ADD COLUMN IF NOT EXISTS address_line1 VARCHAR(100);
        ALTER TABLE user_service.users ADD COLUMN IF NOT EXISTS locality VARCHAR(80);
        ALTER TABLE user_service.users ADD COLUMN IF NOT EXISTS region VARCHAR(40);
        ALTER TABLE user_service.users ADD COLUMN IF NOT EXISTS postal_code VARCHAR(10);
        ALTER TABLE user_service.users ADD COLUMN IF NOT EXISTS country CHAR(2);

        -- Refresh tokens: only the SHA-256 of the opaque token is stored.
        CREATE TABLE IF NOT EXISTS user_service.refresh_tokens (
            id                BIGSERIAL PRIMARY KEY,
            user_id           BIGINT       NOT NULL REFERENCES user_service.users(id) ON DELETE CASCADE,
            family_id         UUID         NOT NULL,
            family_created_at TIMESTAMPTZ  NOT NULL,
            token_hash        VARCHAR(64)  NOT NULL UNIQUE,
            created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
            expires_at        TIMESTAMPTZ  NOT NULL,
            used_at           TIMESTAMPTZ,
            replaced_by_id    BIGINT,
            revoked_at        TIMESTAMPTZ
        );

        -- Failed logins per submitted username or email, independent of client IP.
        CREATE TABLE IF NOT EXISTS user_service.login_failures (
            id           BIGSERIAL PRIMARY KEY,
            login_key    VARCHAR(100) NOT NULL,
            attempted_at TIMESTAMPTZ  NOT NULL
        );

        -- When the tables were created by database init (owned by another role) this role may not
        -- be allowed to touch their indexes; the init script already created them in that case.
        DO $$ BEGIN
            CREATE INDEX IF NOT EXISTS idx_refresh_tokens_family ON user_service.refresh_tokens (family_id);
            CREATE INDEX IF NOT EXISTS idx_refresh_tokens_user ON user_service.refresh_tokens (user_id);
            CREATE INDEX IF NOT EXISTS idx_login_failures_key ON user_service.login_failures (login_key, attempted_at);
        EXCEPTION WHEN insufficient_privilege THEN NULL;
        END $$;";
}
