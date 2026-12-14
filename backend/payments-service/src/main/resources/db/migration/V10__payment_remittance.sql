-- pain.001 RmtInf/Ustrd: lines of up to 140 characters each, stored joined with a space (at most ten lines).
ALTER TABLE payments.payment
    ADD COLUMN remittance_information text NOT NULL DEFAULT '';

ALTER TABLE payments.payment
    ADD CONSTRAINT payment_remittance_information
    CHECK (char_length(remittance_information) <= 1400);
