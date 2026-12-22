CREATE TABLE accounts_service.account_postings (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id BIGINT NOT NULL REFERENCES accounts_service.accounts(id),
    operation_id UUID NOT NULL,
    currency VARCHAR(3) NOT NULL,
    amount NUMERIC(19,2) NOT NULL,
    balance_after NUMERIC(19,2) NOT NULL,
    source VARCHAR(24) NOT NULL,
    user_id BIGINT NOT NULL,
    posted_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (account_id, operation_id)
);

ALTER TABLE accounts_service.movement_reservations ADD COLUMN requested_currency VARCHAR(3);
ALTER TABLE accounts_service.movement_reservations ADD COLUMN requested_scope VARCHAR(8);

-- V8__Cross_currency_settlement.sql: the credit leg of a cross-currency reservation.
ALTER TABLE accounts_service.movement_reservations ADD COLUMN debit_currency VARCHAR(3);
ALTER TABLE accounts_service.movement_reservations ADD COLUMN credit_amount NUMERIC(19,2);
ALTER TABLE accounts_service.movement_reservations ADD COLUMN credit_currency VARCHAR(3);
ALTER TABLE accounts_service.movement_reservations ADD COLUMN fx_rate NUMERIC(19,8);
ALTER TABLE accounts_service.movement_reservations ADD COLUMN fx_quote_id UUID;

ALTER TABLE accounts_service.movement_reservations ADD CONSTRAINT movement_reservation_fx CHECK (
    (debit_currency IS NULL AND credit_amount IS NULL AND credit_currency IS NULL
        AND fx_rate IS NULL AND fx_quote_id IS NULL)
    OR (debit_currency IS NOT NULL AND credit_amount IS NOT NULL AND credit_currency IS NOT NULL
        AND fx_rate IS NOT NULL AND fx_quote_id IS NOT NULL
        AND credit_amount > 0 AND fx_rate > 0 AND debit_currency <> credit_currency));

-- V12__Customer_payments_and_narratives.sql
ALTER TABLE accounts_service.movement_reservations ADD COLUMN to_user_id BIGINT;
ALTER TABLE accounts_service.movement_reservations ADD COLUMN from_narrative VARCHAR(140);
ALTER TABLE accounts_service.movement_reservations ADD COLUMN to_narrative VARCHAR(140);
ALTER TABLE accounts_service.movement_reservations ADD CONSTRAINT movement_reservation_to_user CHECK (
    to_user_id IS NULL
    OR (to_user_id <> user_id AND from_account_id IS NOT NULL AND to_account_id IS NOT NULL AND debit_currency IS NULL));
ALTER TABLE accounts_service.account_postings ADD COLUMN description VARCHAR(200);
