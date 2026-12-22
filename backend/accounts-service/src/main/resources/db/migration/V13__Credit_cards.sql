-- Credit cards: accounts with a credit limit, whose balance goes below zero as the customer spends.
--
-- accounts.credit_limit is what makes an account a credit card. It is null for every other account, including
-- CREDIT accounts opened before this migration, which stay prepaid and can never be overdrawn.
-- New CHECKs are added NOT VALID here and validated by V14, so this migration's locks stay short (as in V8/V9).

ALTER TABLE accounts_service.accounts ADD COLUMN credit_limit NUMERIC(19,2);
ALTER TABLE accounts_service.accounts ADD CONSTRAINT chk_credit_limit
    CHECK (credit_limit IS NULL OR (credit_limit > 0 AND account_type = 'CREDIT')) NOT VALID;

-- Interest and late fees may take a card past its limit, so the limit itself is not part of this CHECK. New
-- spending is held to the limit when it is reserved.
ALTER TABLE accounts_service.accounts DROP CONSTRAINT chk_balance_non_negative;
ALTER TABLE accounts_service.accounts ADD CONSTRAINT chk_balance_non_negative
    CHECK (balance >= 0 OR credit_limit IS NOT NULL) NOT VALID;

-- One open card per customer, also when two applications race.
CREATE UNIQUE INDEX one_open_credit_card ON accounts_service.accounts(user_id)
    WHERE credit_limit IS NOT NULL AND status <> 'CLOSED';

-- What cardholders owe is an asset, so card accounts are the sub-ledger of their own control account.
INSERT INTO accounts_service.gl_accounts (code, name, account_type, is_control) VALUES
    ('CARD_RECEIVABLES', 'Credit card receivables (control)', 'ASSET',  TRUE),
    ('INTEREST_INCOME',  'Interest income',                   'INCOME', FALSE);

ALTER TABLE accounts_service.journal_lines DROP CONSTRAINT journal_line_gl_code;
ALTER TABLE accounts_service.journal_lines ADD CONSTRAINT journal_line_gl_code CHECK (gl_code IN (
    'CLEARING_NOSTRO', 'CUSTOMER_DEPOSITS', 'SUSPENSE', 'OPENING_BALANCE_EQUITY', 'FEE_INCOME', 'INTEREST_EXPENSE',
    'FX_POSITION_BOUGHT', 'FX_POSITION_SOLD', 'CARD_RECEIVABLES', 'INTEREST_INCOME')) NOT VALID;
ALTER TABLE accounts_service.journal_lines DROP CONSTRAINT journal_line_customer_leg;
ALTER TABLE accounts_service.journal_lines ADD CONSTRAINT journal_line_customer_leg CHECK (
    (gl_code IN ('CUSTOMER_DEPOSITS', 'CARD_RECEIVABLES')) = (customer_account_id IS NOT NULL)) NOT VALID;

-- The rate is fixed when the card is opened. revolving is true while a statement was not paid in full by its
-- due date; interest is charged only then.
CREATE TABLE accounts_service.credit_card_terms (
    account_id BIGINT PRIMARY KEY REFERENCES accounts_service.accounts(id),
    annual_rate NUMERIC(9,6) NOT NULL CHECK (annual_rate >= 0 AND annual_rate <= 1),
    revolving BOOLEAN NOT NULL DEFAULT FALSE
);

-- One row per month-end statement. outcome stays null until the due date is closed.
CREATE TABLE accounts_service.credit_card_statements (
    account_id BIGINT NOT NULL REFERENCES accounts_service.accounts(id),
    statement_date DATE NOT NULL,
    closing_balance NUMERIC(19,2) NOT NULL CHECK (closing_balance >= 0),
    minimum_due NUMERIC(19,2) NOT NULL CHECK (minimum_due >= 0),
    due_date DATE NOT NULL,
    outcome VARCHAR(12) CHECK (outcome IN ('NOTHING_DUE', 'PAID', 'MINIMUM', 'MISSED')),
    PRIMARY KEY (account_id, statement_date),
    CHECK (minimum_due <= closing_balance AND due_date > statement_date)
);
