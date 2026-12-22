-- H2 mirror of V7__General_ledger.sql for the in-memory test profile. Keep it in step with V7, V8 (the FX position accounts) and V13 (credit cards).
-- H2 cannot run the PL/pgSQL triggers (balance, same-transaction, append-only) or the privilege block, nor
-- partial indexes. Those are covered by GeneralLedgerPostgresTest and GeneralLedgerMigrationPostgresTest,
-- which run in CI against a real Postgres. Constraints, checks and indexes are mirrored here.
CREATE TABLE accounts_service.gl_accounts (
    code VARCHAR(32) PRIMARY KEY,
    name VARCHAR(80) NOT NULL,
    account_type VARCHAR(10) NOT NULL CHECK (account_type IN ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    is_control BOOLEAN NOT NULL DEFAULT FALSE
);

INSERT INTO accounts_service.gl_accounts (code, name, account_type, is_control) VALUES
    ('CLEARING_NOSTRO', 'Clearing / nostro settlement', 'ASSET', FALSE),
    ('CUSTOMER_DEPOSITS', 'Customer deposits (control)', 'LIABILITY', TRUE),
    ('SUSPENSE', 'Suspense', 'LIABILITY', FALSE),
    ('OPENING_BALANCE_EQUITY', 'Opening balance conversion offset', 'EQUITY', FALSE),
    ('FEE_INCOME', 'Fee income', 'INCOME', FALSE),
    ('INTEREST_EXPENSE', 'Interest expense', 'EXPENSE', FALSE),
    ('FX_POSITION_BOUGHT', 'FX position: currency bought from customers', 'LIABILITY', FALSE),
    ('FX_POSITION_SOLD', 'FX position: currency sold to customers', 'ASSET', FALSE),
    ('CARD_RECEIVABLES', 'Credit card receivables (control)', 'ASSET', TRUE),
    ('INTEREST_INCOME', 'Interest income', 'INCOME', FALSE);

CREATE TABLE accounts_service.journal_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    operation_id UUID NOT NULL,
    source VARCHAR(24) NOT NULL,
    description VARCHAR(200),
    business_date DATE NOT NULL DEFAULT CURRENT_DATE,
    reverses_entry_id BIGINT REFERENCES accounts_service.journal_entries(id),
    posted_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    txid BIGINT NOT NULL DEFAULT 0,
    UNIQUE (operation_id, source),
    UNIQUE (reverses_entry_id)
);

CREATE TABLE accounts_service.journal_lines (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entry_id BIGINT NOT NULL REFERENCES accounts_service.journal_entries(id),
    line_no SMALLINT NOT NULL,
    gl_code VARCHAR(32) NOT NULL CONSTRAINT journal_line_gl_code CHECK (gl_code IN (
        'CLEARING_NOSTRO', 'CUSTOMER_DEPOSITS', 'SUSPENSE', 'OPENING_BALANCE_EQUITY', 'FEE_INCOME', 'INTEREST_EXPENSE',
        'FX_POSITION_BOUGHT', 'FX_POSITION_SOLD', 'CARD_RECEIVABLES', 'INTEREST_INCOME')),
    customer_account_id BIGINT REFERENCES accounts_service.accounts(id),
    side CHAR(1) NOT NULL CHECK (side IN ('D', 'C')),
    currency VARCHAR(3) NOT NULL CHECK (REGEXP_LIKE(currency, '^[A-Z]{3}$')),
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    UNIQUE (entry_id, line_no),
    CONSTRAINT journal_line_customer_leg CHECK (
        (gl_code IN ('CUSTOMER_DEPOSITS', 'CARD_RECEIVABLES')) = (customer_account_id IS NOT NULL))
);

CREATE INDEX journal_lines_customer ON accounts_service.journal_lines(customer_account_id);
CREATE INDEX journal_lines_gl ON accounts_service.journal_lines(gl_code, currency);
CREATE INDEX journal_entries_business_date ON accounts_service.journal_entries(business_date);

CREATE TABLE accounts_service.reconciliation_lease (
    singleton BOOLEAN PRIMARY KEY CHECK (singleton),
    claim_token UUID,
    claimed_until TIMESTAMP WITH TIME ZONE
);
INSERT INTO accounts_service.reconciliation_lease VALUES (TRUE, NULL, NULL);

CREATE TABLE accounts_service.eod_runs (
    business_date DATE PRIMARY KEY,
    status VARCHAR(32) NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'COMPLETED_WITH_EXCEPTIONS', 'FAILED')),
    claim_token UUID,
    claimed_until TIMESTAMP WITH TIME ZONE,
    started_at TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at TIMESTAMP WITH TIME ZONE,
    accounts_processed INT NOT NULL DEFAULT 0,
    exceptions INT NOT NULL DEFAULT 0,
    error VARCHAR(500)
);

CREATE TABLE accounts_service.eod_exceptions (
    business_date DATE NOT NULL REFERENCES accounts_service.eod_runs(business_date),
    account_id BIGINT NOT NULL REFERENCES accounts_service.accounts(id),
    error VARCHAR(500) NOT NULL,
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (business_date, account_id)
);

CREATE TABLE accounts_service.interest_accruals (
    account_id BIGINT NOT NULL REFERENCES accounts_service.accounts(id),
    business_date DATE NOT NULL,
    days INT NOT NULL CHECK (days > 0),
    principal NUMERIC(19,2) NOT NULL,
    annual_rate NUMERIC(9,6) NOT NULL,
    amount NUMERIC(19,8) NOT NULL,
    posted_entry_id BIGINT REFERENCES accounts_service.journal_entries(id),
    PRIMARY KEY (account_id, business_date)
);

CREATE INDEX interest_accruals_unposted ON accounts_service.interest_accruals(account_id, posted_entry_id);

CREATE TABLE accounts_service.interest_carry (
    account_id BIGINT PRIMARY KEY REFERENCES accounts_service.accounts(id),
    residue NUMERIC(19,8) NOT NULL CHECK (residue >= 0)
);

CREATE TABLE accounts_service.fee_arrears (
    account_id BIGINT NOT NULL REFERENCES accounts_service.accounts(id),
    period VARCHAR(7) NOT NULL,
    fee NUMERIC(19,2) NOT NULL,
    charged NUMERIC(19,2) NOT NULL,
    shortfall NUMERIC(19,2) NOT NULL CHECK (shortfall > 0),
    business_date DATE NOT NULL,
    PRIMARY KEY (account_id, period)
);

CREATE TABLE accounts_service.account_eod_snapshots (
    account_id BIGINT NOT NULL REFERENCES accounts_service.accounts(id),
    business_date DATE NOT NULL,
    account_type VARCHAR(20) NOT NULL,
    status VARCHAR(20) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    balance NUMERIC(19,2) NOT NULL,
    held NUMERIC(19,2) NOT NULL,
    PRIMARY KEY (account_id, business_date)
);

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
