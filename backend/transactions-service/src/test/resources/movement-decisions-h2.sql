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
    CONSTRAINT movement_decision_fx CHECK (
        (fx_quote_id IS NULL AND fx_rate IS NULL AND fx_debit_currency IS NULL
            AND fx_credit_amount IS NULL AND fx_credit_currency IS NULL)
        OR (fx_quote_id IS NOT NULL AND fx_rate IS NOT NULL AND fx_debit_currency IS NOT NULL
            AND fx_credit_amount IS NOT NULL AND fx_credit_currency IS NOT NULL))
);

CREATE INDEX movement_decisions_recovery ON transactions_service.movement_decisions (user_id, finalized, created_at);
