-- Cross-currency settlement.
--
-- 1. Two FX position accounts in the chart. A conversion posts one entry that balances in each currency on its
--    own: the source currency against FX_POSITION_BOUGHT (credit) and the destination currency against
--    FX_POSITION_SOLD (debit). Per currency, the net of the two accounts is the bank's open position.
-- 2. The journal_line_gl_code CHECK accepts them. The new set is a superset of the old one, so existing rows
--    satisfy it. It is added NOT VALID here (new rows are checked at once, with only a brief lock) and validated
--    against the existing journal by V9, in its own transaction, so the full scan does not extend this lock.
-- 3. movement_reservations carries the credit leg, so a reservation is replayed, committed or released with
--    exactly the amounts, rate and quote it was made with.

INSERT INTO accounts_service.gl_accounts (code, name, account_type, is_control) VALUES
    ('FX_POSITION_BOUGHT', 'FX position: currency bought from customers', 'LIABILITY', FALSE),
    ('FX_POSITION_SOLD',   'FX position: currency sold to customers',     'ASSET',     FALSE);

ALTER TABLE accounts_service.journal_lines DROP CONSTRAINT journal_line_gl_code;
ALTER TABLE accounts_service.journal_lines ADD CONSTRAINT journal_line_gl_code CHECK (gl_code IN (
    'CLEARING_NOSTRO', 'CUSTOMER_DEPOSITS', 'SUSPENSE', 'OPENING_BALANCE_EQUITY', 'FEE_INCOME', 'INTEREST_EXPENSE',
    'FX_POSITION_BOUGHT', 'FX_POSITION_SOLD')) NOT VALID;

-- amount stays the debit leg, in the source account's currency.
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
