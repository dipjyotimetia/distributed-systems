ALTER TABLE payments.payment
    ADD COLUMN merchant_category text NOT NULL DEFAULT '';

ALTER TABLE payments.payment
    ADD CONSTRAINT payment_merchant_category
    CHECK (merchant_category = '' OR merchant_category ~ '^[0-9]{4}$');
