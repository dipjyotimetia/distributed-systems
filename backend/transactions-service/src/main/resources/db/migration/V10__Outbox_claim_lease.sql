-- A relay leases one row before publishing so a second replica cannot send the
-- same row while the first is still waiting on the broker. The token guards the
-- follow-up update: a relay whose lease expired cannot overwrite the outcome of
-- the relay that reclaimed the row.
ALTER TABLE transactions_service.event_outbox
    ADD COLUMN IF NOT EXISTS claimed_until TIMESTAMPTZ;
ALTER TABLE transactions_service.event_outbox
    ADD COLUMN IF NOT EXISTS claim_token UUID;
