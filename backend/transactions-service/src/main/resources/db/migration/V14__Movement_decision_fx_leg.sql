-- Cross-currency settlement: the decision row carries the credit leg the ledger was asked to post, so that
-- recovery (COMMIT after a crash, COMPENSATE of an abandoned hold) re-sends exactly what RESERVE sent.
-- amount stays the debit leg in the source account's currency. All five columns are set together or not at all.
ALTER TABLE transactions_service.movement_decisions ADD COLUMN fx_quote_id UUID;
ALTER TABLE transactions_service.movement_decisions ADD COLUMN fx_rate NUMERIC(19,8);
ALTER TABLE transactions_service.movement_decisions ADD COLUMN fx_debit_currency VARCHAR(3);
ALTER TABLE transactions_service.movement_decisions ADD COLUMN fx_credit_amount NUMERIC(19,2);
ALTER TABLE transactions_service.movement_decisions ADD COLUMN fx_credit_currency VARCHAR(3);

ALTER TABLE transactions_service.movement_decisions ADD CONSTRAINT movement_decision_fx CHECK (
    (fx_quote_id IS NULL AND fx_rate IS NULL AND fx_debit_currency IS NULL
        AND fx_credit_amount IS NULL AND fx_credit_currency IS NULL)
    OR (fx_quote_id IS NOT NULL AND fx_rate IS NOT NULL AND fx_debit_currency IS NOT NULL
        AND fx_credit_amount IS NOT NULL AND fx_credit_currency IS NOT NULL));
