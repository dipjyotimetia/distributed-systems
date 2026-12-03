-- HELD: a transfer or withdrawal accepted but not yet released by an operator. No ledger hold exists.
-- The new CHECK is added NOT VALID (no table scan under the lock) and validated in V13.
ALTER TABLE transactions_service.transactions DROP CONSTRAINT chk_transaction_status;
ALTER TABLE transactions_service.transactions ADD CONSTRAINT chk_transaction_status
    CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED', 'CANCELLED', 'HELD')) NOT VALID;

-- Currency of the source account, resolved when the outbound movement was accepted. Limits are
-- evaluated in this currency (converted to the limit currency); NULL means the limit currency.
ALTER TABLE transactions_service.transactions ADD COLUMN source_currency VARCHAR(3);

-- Operator who released or rejected a HELD transaction.
ALTER TABLE transactions_service.transactions ADD COLUMN resolved_by BIGINT;

-- FX pricing recorded on the transaction: amount is the source leg, fx_converted_amount the target leg.
ALTER TABLE transactions_service.transactions ADD COLUMN fx_quote_id UUID;
ALTER TABLE transactions_service.transactions ADD COLUMN fx_rate NUMERIC(19,8);
ALTER TABLE transactions_service.transactions ADD COLUMN fx_source_currency VARCHAR(3);
ALTER TABLE transactions_service.transactions ADD COLUMN fx_target_currency VARCHAR(3);
ALTER TABLE transactions_service.transactions ADD COLUMN fx_converted_amount NUMERIC(19,4);
