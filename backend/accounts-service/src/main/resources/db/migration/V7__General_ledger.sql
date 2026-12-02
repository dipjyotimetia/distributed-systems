-- Double-entry general ledger. Amounts are NUMERIC(19,2) in major units, like accounts.balance.
-- Customer accounts form the sub-ledger of the CUSTOMER_DEPOSITS liability control account.

CREATE TABLE accounts_service.gl_accounts (
    code VARCHAR(32) PRIMARY KEY,
    name VARCHAR(80) NOT NULL,
    account_type VARCHAR(10) NOT NULL CHECK (account_type IN ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    is_control BOOLEAN NOT NULL DEFAULT FALSE
);

INSERT INTO accounts_service.gl_accounts (code, name, account_type, is_control) VALUES
    ('CLEARING_NOSTRO',         'Clearing / nostro settlement',      'ASSET',     FALSE),
    ('CUSTOMER_DEPOSITS',       'Customer deposits (control)',       'LIABILITY', TRUE),
    ('SUSPENSE',                'Suspense',                          'LIABILITY', FALSE),
    ('OPENING_BALANCE_EQUITY',  'Opening balance conversion offset', 'EQUITY',    FALSE),
    ('FEE_INCOME',              'Fee income',                        'INCOME',    FALSE),
    ('INTEREST_EXPENSE',        'Interest expense',                  'EXPENSE',   FALSE);

CREATE TABLE accounts_service.journal_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    operation_id UUID NOT NULL,
    source VARCHAR(24) NOT NULL,
    description VARCHAR(200),
    business_date DATE NOT NULL DEFAULT CURRENT_DATE,
    reverses_entry_id BIGINT REFERENCES accounts_service.journal_entries(id),
    posted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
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
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    UNIQUE (entry_id, line_no),
    -- Customer legs live on the deposits control account and nowhere else.
    CONSTRAINT journal_line_customer_leg CHECK (
        (gl_code = 'CUSTOMER_DEPOSITS') = (customer_account_id IS NOT NULL))
);

CREATE INDEX journal_lines_customer ON accounts_service.journal_lines(customer_account_id)
    WHERE customer_account_id IS NOT NULL;
CREATE INDEX journal_lines_gl ON accounts_service.journal_lines(gl_code, currency);
CREATE INDEX journal_entries_business_date ON accounts_service.journal_entries(business_date);

-- Invariant: every entry has at least two lines, balances per currency, and customer legs use the
-- account's own currency. Deferred so that an entry and its lines can be inserted in any order
-- within one transaction; it is checked at commit.
CREATE FUNCTION accounts_service.gl_assert_entry_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_entry BIGINT;
    v_lines INT;
    v_bad RECORD;
BEGIN
    IF TG_TABLE_NAME = 'journal_entries' THEN
        v_entry := NEW.id;
    ELSE
        v_entry := NEW.entry_id;
    END IF;

    SELECT COUNT(*) INTO v_lines FROM accounts_service.journal_lines WHERE entry_id = v_entry;
    IF v_lines < 2 THEN
        RAISE EXCEPTION 'journal entry % must have at least two lines (has %)', v_entry, v_lines
            USING ERRCODE = '23514';
    END IF;

    SELECT currency, SUM(CASE side WHEN 'D' THEN amount ELSE -amount END) AS net INTO v_bad
    FROM accounts_service.journal_lines WHERE entry_id = v_entry
    GROUP BY currency
    HAVING SUM(CASE side WHEN 'D' THEN amount ELSE -amount END) <> 0
    LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'journal entry % is unbalanced in % (debits - credits = %)', v_entry, v_bad.currency, v_bad.net
            USING ERRCODE = '23514';
    END IF;

    IF EXISTS (SELECT 1 FROM accounts_service.journal_lines l
               JOIN accounts_service.accounts a ON a.id = l.customer_account_id
               WHERE l.entry_id = v_entry AND a.currency <> l.currency) THEN
        RAISE EXCEPTION 'journal entry % posts a customer leg in a currency other than the account currency', v_entry
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER journal_lines_balanced
    AFTER INSERT ON accounts_service.journal_lines
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION accounts_service.gl_assert_entry_balanced();

CREATE CONSTRAINT TRIGGER journal_entries_have_lines
    AFTER INSERT ON accounts_service.journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION accounts_service.gl_assert_entry_balanced();

-- Append-only: corrections are contra-entries (journal_entries.reverses_entry_id), never edits.
CREATE FUNCTION accounts_service.gl_forbid_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% on accounts_service.% is not allowed: the journal is append-only (post a reversal instead)',
        TG_OP, TG_TABLE_NAME USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER journal_entries_append_only BEFORE UPDATE OR DELETE ON accounts_service.journal_entries
    FOR EACH ROW EXECUTE FUNCTION accounts_service.gl_forbid_mutation();
CREATE TRIGGER journal_lines_append_only BEFORE UPDATE OR DELETE ON accounts_service.journal_lines
    FOR EACH ROW EXECUTE FUNCTION accounts_service.gl_forbid_mutation();
CREATE TRIGGER journal_entries_no_truncate BEFORE TRUNCATE ON accounts_service.journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION accounts_service.gl_forbid_mutation();
CREATE TRIGGER journal_lines_no_truncate BEFORE TRUNCATE ON accounts_service.journal_lines
    FOR EACH STATEMENT EXECUTE FUNCTION accounts_service.gl_forbid_mutation();

-- Convert existing balances: one opening entry per funded account, offset to equity.
INSERT INTO accounts_service.journal_entries (operation_id, source, description)
SELECT md5('gl-opening:' || a.id)::uuid, 'GL_CONVERSION', 'Opening balance at ledger conversion'
FROM accounts_service.accounts a WHERE a.balance <> 0;

INSERT INTO accounts_service.journal_lines (entry_id, line_no, gl_code, customer_account_id, side, currency, amount)
SELECT e.id, 1, 'OPENING_BALANCE_EQUITY', NULL, CASE WHEN a.balance > 0 THEN 'D' ELSE 'C' END, a.currency, abs(a.balance)
FROM accounts_service.accounts a
JOIN accounts_service.journal_entries e ON e.operation_id = md5('gl-opening:' || a.id)::uuid AND e.source = 'GL_CONVERSION'
WHERE a.balance <> 0;

INSERT INTO accounts_service.journal_lines (entry_id, line_no, gl_code, customer_account_id, side, currency, amount)
SELECT e.id, 2, 'CUSTOMER_DEPOSITS', a.id, CASE WHEN a.balance > 0 THEN 'C' ELSE 'D' END, a.currency, abs(a.balance)
FROM accounts_service.accounts a
JOIN accounts_service.journal_entries e ON e.operation_id = md5('gl-opening:' || a.id)::uuid AND e.source = 'GL_CONVERSION'
WHERE a.balance <> 0;

-- End-of-day batch state.
CREATE TABLE accounts_service.eod_runs (
    business_date DATE PRIMARY KEY,
    status VARCHAR(10) NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    claim_token UUID,
    claimed_until TIMESTAMPTZ,
    started_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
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

CREATE INDEX interest_accruals_unposted ON accounts_service.interest_accruals(account_id) WHERE posted_entry_id IS NULL;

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
