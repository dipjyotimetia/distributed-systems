-- Successful password logins record when the user signed in.
SET search_path TO user_service;

ALTER TABLE users ADD COLUMN IF NOT EXISTS last_login_at TIMESTAMPTZ;
