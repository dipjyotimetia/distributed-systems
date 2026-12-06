-- Outbox: transient publish failures (broker or registry unavailable, timeouts) back off instead of
-- counting toward quarantine. The relay leases a backing-off row until its next attempt
-- (claimed_until in the future), which also holds back later rows, so publication stays in id order.
ALTER TABLE transactions_service.event_outbox
    ADD COLUMN IF NOT EXISTS transient_failures INT NOT NULL DEFAULT 0;

-- Customer movements: count worker attempts per stage so a movement the ledger never resolves stops
-- retrying (REVIEW_REQUIRED) instead of looping forever, and record the last worker error.
-- COMPENSATE is an operator-requested stage: the worker releases any ledger reservation and the limit
-- charge, then rejects the movement (docs/money-movement-recovery.md, "Movements in REVIEW_REQUIRED").
ALTER TABLE transactions_service.customer_movements
    ADD COLUMN IF NOT EXISTS attempts INT NOT NULL DEFAULT 0;
ALTER TABLE transactions_service.customer_movements
    ADD COLUMN IF NOT EXISTS last_error VARCHAR(1000);

ALTER TABLE transactions_service.customer_movements
    DROP CONSTRAINT IF EXISTS customer_movements_stage_check;
ALTER TABLE transactions_service.customer_movements
    ADD CONSTRAINT customer_movements_stage_check
    CHECK (stage IN ('SCREENING', 'RESERVE', 'POST', 'POSTED', 'REJECTED', 'REVIEW_REQUIRED', 'COMPENSATE'));

DROP INDEX IF EXISTS transactions_service.customer_movements_work;
CREATE INDEX customer_movements_work ON transactions_service.customer_movements(next_attempt, id)
    WHERE stage IN ('SCREENING', 'RESERVE', 'POST', 'COMPENSATE');
