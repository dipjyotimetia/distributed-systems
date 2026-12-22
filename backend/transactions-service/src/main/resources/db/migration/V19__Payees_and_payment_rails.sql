-- Saved payees. Money sent to one is a WITHDRAWAL row that keeps its own copy of the rail and destination,
-- so deleting a payee does not change past payments.
CREATE TABLE transactions_service.payees (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL,
    rail VARCHAR(16) NOT NULL,
    name VARCHAR(80) NOT NULL,
    destination VARCHAR(280) NOT NULL,
    bsb VARCHAR(6),
    account_number VARCHAR(9),
    pay_id VARCHAR(254),
    biller_code VARCHAR(10),
    crn VARCHAR(20),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_payee_destination UNIQUE (user_id, rail, destination),
    CONSTRAINT chk_payee_rail CHECK (
        (rail = 'ACCOUNT' AND bsb ~ '^[0-9]{6}$' AND account_number ~ '^[0-9]{5,9}$'
            AND pay_id IS NULL AND biller_code IS NULL AND crn IS NULL)
        OR (rail = 'PAYID' AND pay_id IS NOT NULL
            AND bsb IS NULL AND account_number IS NULL AND biller_code IS NULL AND crn IS NULL)
        OR (rail = 'BPAY' AND biller_code ~ '^[0-9]{3,10}$' AND crn ~ '^[0-9]{2,20}$'
            AND bsb IS NULL AND account_number IS NULL AND pay_id IS NULL))
);

ALTER TABLE transactions_service.transactions
    ADD COLUMN payment_rail VARCHAR(16),
    ADD COLUMN payee_destination VARCHAR(280),
    ADD CONSTRAINT chk_transaction_payment_rail CHECK (
        (payment_rail IS NULL AND payee_destination IS NULL)
        OR (payment_rail IN ('ACCOUNT', 'PAYID', 'BPAY') AND payee_destination IS NOT NULL AND type = 'WITHDRAWAL'));
