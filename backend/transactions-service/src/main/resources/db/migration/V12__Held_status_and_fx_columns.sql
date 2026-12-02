-- HELD: a large transfer accepted but not yet released by an operator. No ledger hold exists.
ALTER TABLE transactions_service.transactions DROP CONSTRAINT chk_transaction_status;
ALTER TABLE transactions_service.transactions ADD CONSTRAINT chk_transaction_status
    CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED', 'CANCELLED', 'HELD'));

-- FX pricing recorded on the transaction: amount is the source leg, fx_converted_amount the target leg.
ALTER TABLE transactions_service.transactions ADD COLUMN fx_quote_id UUID;
ALTER TABLE transactions_service.transactions ADD COLUMN fx_rate NUMERIC(19,8);
ALTER TABLE transactions_service.transactions ADD COLUMN fx_source_currency VARCHAR(3);
ALTER TABLE transactions_service.transactions ADD COLUMN fx_target_currency VARCHAR(3);
ALTER TABLE transactions_service.transactions ADD COLUMN fx_converted_amount NUMERIC(19,4);
