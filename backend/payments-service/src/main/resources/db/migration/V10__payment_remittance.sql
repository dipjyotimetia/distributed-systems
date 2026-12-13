ALTER TABLE payments.payment
    ADD COLUMN remittance_information text NOT NULL DEFAULT '';

ALTER TABLE payments.payment
    ADD CONSTRAINT payment_remittance_information
    CHECK (char_length(remittance_information) <= 140);
