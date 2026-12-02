-- H2 mirror of V7__General_ledger.sql for the in-memory test profile. It has no triggers: the Postgres
-- integration tests (GeneralLedgerPostgresTest) cover the balance and append-only triggers.
CREATE TABLE accounts_service.gl_accounts (
    code VARCHAR(32) PRIMARY KEY,
    name VARCHAR(80) NOT NULL,
    account_type VARCHAR(10) NOT NULL,
    is_control BOOLEAN NOT NULL DEFAULT FALSE
);

INSERT INTO accounts_service.gl_accounts (code, name, account_type, is_control) VALUES
    ('CLEARING_NOSTRO', 'Clearing / nostro settlement', 'ASSET', FALSE),
    ('CUSTOMER_DEPOSITS', 'Customer deposits (control)', 'LIABILITY', TRUE),
    ('SUSPENSE', 'Suspense', 'LIABILITY', FALSE),
    ('OPENING_BALANCE_EQUITY', 'Opening balance conversion offset', 'EQUITY', FALSE),
    ('FEE_INCOME', 'Fee income', 'INCOME', FALSE),
    ('INTEREST_EXPENSE', 'Interest expense', 'EXPENSE', FALSE);

CREATE TABLE accounts_service.journal_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    operation_id UUID NOT NULL,
    source VARCHAR(24) NOT NULL,
    description VARCHAR(200),
    business_date DATE NOT NULL DEFAULT CURRENT_DATE,
    reverses_entry_id BIGINT REFERENCES accounts_service.journal_entries(id),
    posted_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (operation_id, source),
    UNIQUE (reverses_entry_id)
);

CREATE TABLE accounts_service.journal_lines (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entry_id BIGINT NOT NULL REFERENCES accounts_service.journal_entries(id),
    line_no SMALLINT NOT NULL,
    gl_code VARCHAR(32) NOT NULL REFERENCES accounts_service.gl_accounts(code),
    customer_account_id BIGINT REFERENCES accounts_service.accounts(id),
    side CHAR(1) NOT NULL CHECK (side IN ('D', 'C')),
    currency VARCHAR(3) NOT NULL,
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    UNIQUE (entry_id, line_no),
    CONSTRAINT journal_line_customer_leg CHECK (
        (gl_code = 'CUSTOMER_DEPOSITS') = (customer_account_id IS NOT NULL))
);

CREATE TABLE accounts_service.eod_runs (
    business_date DATE PRIMARY KEY,
    status VARCHAR(10) NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    claim_token UUID,
    claimed_until TIMESTAMP WITH TIME ZONE,
    started_at TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at TIMESTAMP WITH TIME ZONE,
    accounts_processed INT NOT NULL DEFAULT 0,
    error VARCHAR(500)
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
