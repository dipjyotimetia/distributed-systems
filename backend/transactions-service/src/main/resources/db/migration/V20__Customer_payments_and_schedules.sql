-- Payments to another customer of this bank. The payer's row stays a WITHDRAWAL to a payee and also keeps who and
-- which account receives it, so a payment held for review can be released later. The receiver gets their own
-- DEPOSIT row, linked by received_from_id; the unique constraint means one payment can be received only once.
ALTER TABLE transactions_service.transactions
    ADD COLUMN payee_account_id BIGINT,
    ADD COLUMN payee_user_id BIGINT,
    ADD COLUMN payer_name VARCHAR(80),
    ADD COLUMN received_from_id BIGINT UNIQUE REFERENCES transactions_service.transactions (id) DEFERRABLE INITIALLY DEFERRED,
    ADD CONSTRAINT chk_transaction_payee_account CHECK (
        (payee_account_id IS NULL AND payee_user_id IS NULL AND payer_name IS NULL)
        OR (payee_account_id IS NOT NULL AND payee_user_id IS NOT NULL AND payer_name IS NOT NULL
            AND payment_rail = 'ACCOUNT'));

ALTER TABLE transactions_service.movement_decisions ADD COLUMN to_user_id BIGINT;

-- Payments a customer has asked for in advance. next_date is the next payment to make and is null once none is left.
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
    claimed_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_scheduled_payment_key UNIQUE (user_id, idempotency_key),
    CONSTRAINT chk_scheduled_payment_dates CHECK (end_date IS NULL OR end_date >= start_date),
    CONSTRAINT chk_scheduled_payment_next CHECK ((status = 'ACTIVE') = (next_date IS NOT NULL))
);

CREATE INDEX scheduled_payments_due ON transactions_service.scheduled_payments (next_date) WHERE status = 'ACTIVE';
CREATE INDEX scheduled_payments_payee ON transactions_service.scheduled_payments (user_id, payee_id);

-- One row per date a scheduled payment was attempted and settled one way or the other.
CREATE TABLE transactions_service.scheduled_payment_runs (
    schedule_id UUID NOT NULL REFERENCES transactions_service.scheduled_payments (id),
    run_date DATE NOT NULL,
    outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('PAID', 'UNDER_REVIEW', 'FAILED')),
    transaction_id BIGINT REFERENCES transactions_service.transactions (id) DEFERRABLE INITIALLY DEFERRED,
    failure_code VARCHAR(64),
    failure_detail VARCHAR(300),
    recorded_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (schedule_id, run_date),
    CHECK ((outcome = 'FAILED') = (transaction_id IS NULL))
);
