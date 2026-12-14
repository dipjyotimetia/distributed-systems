-- New rows that omit a currency are Australian dollars, matching settlement.
-- Existing accounts keep the currency they were opened with.
ALTER TABLE accounts_service.accounts ALTER COLUMN currency SET DEFAULT 'AUD';
