CREATE TABLE transactions_service.movement_decisions (
    operation_id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL,
    from_account_id BIGINT,
    to_account_id BIGINT,
    amount NUMERIC(19,2) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    state VARCHAR(16) NOT NULL CHECK (state IN ('STARTED', 'COMMITTED', 'ABORTED', 'READY_TO_POST')),
    ledger_id BIGINT REFERENCES transactions_service.transactions (id),
    finalized BOOLEAN NOT NULL DEFAULT FALSE,
    -- V14__Movement_decision_fx_leg.sql
    fx_quote_id UUID,
    fx_rate NUMERIC(19,8),
    fx_debit_currency VARCHAR(3),
    fx_credit_amount NUMERIC(19,2),
    fx_credit_currency VARCHAR(3),
    -- V20__Customer_payments_and_schedules.sql
    to_user_id BIGINT,
    CONSTRAINT movement_decision_fx CHECK (
        (fx_quote_id IS NULL AND fx_rate IS NULL AND fx_debit_currency IS NULL
            AND fx_credit_amount IS NULL AND fx_credit_currency IS NULL)
        OR (fx_quote_id IS NOT NULL AND fx_rate IS NOT NULL AND fx_debit_currency IS NOT NULL
            AND fx_credit_amount IS NOT NULL AND fx_credit_currency IS NOT NULL))
);

CREATE INDEX movement_decisions_recovery ON transactions_service.movement_decisions (user_id, finalized, created_at);

-- V20__Customer_payments_and_schedules.sql
CREATE TABLE transactions_service.scheduled_payments (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    from_account_id BIGINT NOT NULL,
    payee_id UUID NOT NULL,
    -- Copies, so a finished schedule still reads correctly after its payee is deleted.
    rail VARCHAR(16) NOT NULL,
    payee_name VARCHAR(80) NOT NULL,
    payee_destination VARCHAR(280) NOT NULL,
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    reference VARCHAR(280),
    frequency VARCHAR(16) NOT NULL CHECK (frequency IN ('ONCE', 'WEEKLY', 'FORTNIGHTLY', 'MONTHLY', 'QUARTERLY')),
    start_date DATE NOT NULL,
    end_date DATE,
    occurrences INT NOT NULL DEFAULT 0,
    next_date DATE,
    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'FINISHED', 'CANCELLED')),
    attempts INT NOT NULL DEFAULT 0,
    claim_token UUID,
    claimed_until TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_scheduled_payment_key UNIQUE (user_id, idempotency_key),
    CONSTRAINT chk_scheduled_payment_dates CHECK (end_date IS NULL OR end_date >= start_date),
    CONSTRAINT chk_scheduled_payment_next CHECK ((status = 'ACTIVE') = (next_date IS NOT NULL))
);

CREATE INDEX scheduled_payments_due ON transactions_service.scheduled_payments (next_date);
CREATE INDEX scheduled_payments_payee ON transactions_service.scheduled_payments (user_id, payee_id);

-- One row per date a scheduled payment was attempted and settled one way or the other.
CREATE TABLE transactions_service.scheduled_payment_runs (
    schedule_id UUID NOT NULL REFERENCES transactions_service.scheduled_payments (id),
    run_date DATE NOT NULL,
    outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('PAID', 'UNDER_REVIEW', 'FAILED')),
    transaction_id BIGINT REFERENCES transactions_service.transactions (id),
    failure_code VARCHAR(64),
    failure_detail VARCHAR(300),
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (schedule_id, run_date),
    CHECK ((outcome = 'FAILED') = (transaction_id IS NULL))
);
