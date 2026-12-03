-- Mandate-bound agent payments (docs/specs/ai-agents/design.md section 1).
-- A mandate is a signed, revocable permission for the banking agent to pay named payees from one account within
-- caps. The service re-verifies terms_signature and takes the row FOR UPDATE on every payment; the CHECK
-- constraints below are a last line of defence if application code ever gets the arithmetic wrong.

CREATE TABLE transactions_service.agent_mandates (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL,
    from_account_id BIGINT NOT NULL,
    payee_account_ids BIGINT[] NOT NULL,
    currency CHAR(3) NOT NULL,
    max_amount_per_payment NUMERIC(19,4) NOT NULL,
    max_total_amount NUMERIC(19,4) NOT NULL,
    max_uses INTEGER NOT NULL,
    step_up_threshold NUMERIC(19,4),
    valid_until TIMESTAMP WITH TIME ZONE NOT NULL,
    purpose VARCHAR(200) NOT NULL,
    status VARCHAR(16) NOT NULL,
    used_amount NUMERIC(19,4) NOT NULL DEFAULT 0,
    used_count INTEGER NOT NULL DEFAULT 0,
    terms_signature VARCHAR(64) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT agent_mandates_status CHECK (status IN ('ACTIVE', 'REVOKED', 'EXHAUSTED', 'EXPIRED')),
    CONSTRAINT agent_mandates_payees CHECK (cardinality(payee_account_ids) BETWEEN 1 AND 20),
    CONSTRAINT agent_mandates_per_payment CHECK (max_amount_per_payment > 0),
    CONSTRAINT agent_mandates_total CHECK (max_total_amount >= max_amount_per_payment),
    CONSTRAINT agent_mandates_uses CHECK (max_uses BETWEEN 1 AND 1000),
    CONSTRAINT agent_mandates_step_up CHECK (step_up_threshold IS NULL OR step_up_threshold >= 0),
    CONSTRAINT agent_mandates_used CHECK (used_amount >= 0 AND used_count >= 0
        AND used_amount <= max_total_amount AND used_count <= max_uses)
);
CREATE INDEX agent_mandates_user ON transactions_service.agent_mandates (user_id, created_at DESC);

-- One row per payment attempt that was admitted under the mandate. transaction_id stays NULL while the transfer
-- is in flight (the usage is reserved under the mandate's row lock before the transfer runs, because the transfer
-- commits in its own database transactions and posts to the ledger over gRPC). It is set when the transfer
-- returns, and the row is deleted again if the transfer is refused. claimed_at is the last time an attempt took
-- ownership of the in-flight row, so a retry does not race the attempt that is still running.
CREATE TABLE transactions_service.agent_mandate_payments (
    id BIGSERIAL PRIMARY KEY,
    mandate_id UUID NOT NULL REFERENCES transactions_service.agent_mandates (id),
    transaction_id BIGINT,
    amount NUMERIC(19,4) NOT NULL,
    to_account_id BIGINT NOT NULL,
    agent_run_id VARCHAR(100) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    claimed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT agent_mandate_payments_amount CHECK (amount > 0),
    CONSTRAINT agent_mandate_payments_key UNIQUE (mandate_id, idempotency_key)
);

-- Append-only audit trail. Refusals are written in their own transaction so they survive the rollback of the
-- refused payment.
CREATE TABLE transactions_service.agent_mandate_events (
    id BIGSERIAL PRIMARY KEY,
    mandate_id UUID NOT NULL,
    user_id BIGINT NOT NULL,
    event_type VARCHAR(40) NOT NULL,
    detail JSONB NOT NULL DEFAULT '{}'::jsonb,
    agent_run_id VARCHAR(100),
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX agent_mandate_events_mandate ON transactions_service.agent_mandate_events (mandate_id, id);

CREATE FUNCTION transactions_service.agent_mandate_events_forbid_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% on transactions_service.% is not allowed: the mandate event log is append-only',
        TG_OP, TG_TABLE_NAME USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER agent_mandate_events_append_only BEFORE UPDATE OR DELETE ON transactions_service.agent_mandate_events
    FOR EACH ROW EXECUTE FUNCTION transactions_service.agent_mandate_events_forbid_mutation();
CREATE TRIGGER agent_mandate_events_no_truncate BEFORE TRUNCATE ON transactions_service.agent_mandate_events
    FOR EACH STATEMENT EXECUTE FUNCTION transactions_service.agent_mandate_events_forbid_mutation();
