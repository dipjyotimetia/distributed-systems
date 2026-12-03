-- Takes only a SHARE UPDATE EXCLUSIVE lock, so reads and writes continue while existing rows are checked.
ALTER TABLE transactions_service.transactions VALIDATE CONSTRAINT chk_transaction_status;
