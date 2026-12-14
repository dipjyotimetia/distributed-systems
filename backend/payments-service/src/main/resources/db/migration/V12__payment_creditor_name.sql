ALTER TABLE payments.payment
    ADD COLUMN creditor_name text NOT NULL DEFAULT '';

ALTER TABLE payments.payment
    ADD CONSTRAINT payment_creditor_name
    CHECK (char_length(creditor_name) <= 140);
