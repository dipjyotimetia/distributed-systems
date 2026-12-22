-- Payments between two customers: the owner of the destination account when it is not user_id. The reservation
-- keeps it, so a commit or release is matched against exactly what was reserved.
-- Narratives are the statement text of each side, stored at RESERVE and copied to the posting at COMMIT.
ALTER TABLE accounts_service.movement_reservations ADD COLUMN to_user_id BIGINT;
ALTER TABLE accounts_service.movement_reservations ADD COLUMN from_narrative VARCHAR(140);
ALTER TABLE accounts_service.movement_reservations ADD COLUMN to_narrative VARCHAR(140);
ALTER TABLE accounts_service.movement_reservations ADD CONSTRAINT movement_reservation_to_user CHECK (
    to_user_id IS NULL
    OR (to_user_id <> user_id AND from_account_id IS NOT NULL AND to_account_id IS NOT NULL AND debit_currency IS NULL));

ALTER TABLE accounts_service.account_postings ADD COLUMN description VARCHAR(200);
