ALTER TABLE transactions_service.transactions
    ADD COLUMN category VARCHAR(32),
    ADD COLUMN merchant_category_code VARCHAR(4),
    ADD COLUMN counterparty_name VARCHAR(80),
    ADD COLUMN category_source VARCHAR(16) NOT NULL DEFAULT 'SYSTEM';

-- Rows that existed before categories were stored take the type default.
UPDATE transactions_service.transactions
SET category = CASE type
    WHEN 'DEPOSIT' THEN 'INCOME'
    WHEN 'WITHDRAWAL' THEN 'CASH'
    WHEN 'TRANSFER' THEN 'TRANSFER'
    ELSE 'OTHER'
END
WHERE category IS NULL;

ALTER TABLE transactions_service.transactions
    ALTER COLUMN category SET NOT NULL;

ALTER TABLE transactions_service.transactions
    ADD CONSTRAINT chk_transaction_category CHECK (category IN (
        'INCOME', 'TRANSFER', 'CASH', 'GROCERIES', 'DINING', 'TRANSPORT', 'TRAVEL',
        'UTILITIES', 'SHOPPING', 'HEALTH', 'ENTERTAINMENT', 'EDUCATION', 'INSURANCE', 'FEES', 'OTHER'
    )),
    ADD CONSTRAINT chk_transaction_category_source CHECK (category_source IN ('SYSTEM', 'CUSTOMER')),
    ADD CONSTRAINT chk_transaction_mcc CHECK (
        merchant_category_code IS NULL OR merchant_category_code ~ '^[0-9]{4}$'
    );

CREATE INDEX idx_transactions_user_category_created
    ON transactions_service.transactions (user_id, created_at DESC, category);

-- An insert that omits category (seed scripts, operator SQL) is classified from its type.
-- An explicit value, including OTHER, is left as written. Defaults are applied before this trigger,
-- so category_source still defaults to SYSTEM when the column is omitted.
CREATE OR REPLACE FUNCTION transactions_service.assign_transaction_category()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.category IS NULL THEN
        NEW.category := CASE NEW.type
            WHEN 'DEPOSIT' THEN 'INCOME'
            WHEN 'WITHDRAWAL' THEN 'CASH'
            WHEN 'TRANSFER' THEN 'TRANSFER'
            ELSE 'OTHER'
        END;
    END IF;
    IF NEW.category_source IS NULL THEN
        NEW.category_source := 'SYSTEM';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_assign_transaction_category
    BEFORE INSERT ON transactions_service.transactions
    FOR EACH ROW
    EXECUTE FUNCTION transactions_service.assign_transaction_category();
