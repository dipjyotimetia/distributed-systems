-- SFTP delivery of a settlement export has its own state, so a persistent SFTP failure cannot hold back the
-- S3 upload (uploaded_at) of this or any later business date. SKIPPED is the state of rows created while
-- SFTP was off (including every row that exists today): they are never delivered retroactively, because a
-- business date already reconciled from the S3 file must not receive a second evidence source.
ALTER TABLE clearing.settlement_export
    ADD COLUMN sftp_status text NOT NULL DEFAULT 'SKIPPED' CHECK (sftp_status IN ('SKIPPED', 'PENDING', 'DELIVERED'));
CREATE INDEX settlement_export_sftp_pending ON clearing.settlement_export (business_date) WHERE sftp_status = 'PENDING';

-- DELIVERED: sent, and no acknowledgement is expected (the fixed-width settlement file). Only SENT files are
-- polled for acknowledgements, so files that are never acknowledged cannot crowd out the ones that are.
ALTER TABLE clearing.file_exchange DROP CONSTRAINT file_exchange_status_check;
ALTER TABLE clearing.file_exchange ADD CONSTRAINT file_exchange_status_check
    CHECK (status IN ('PROCESSED', 'REJECTED', 'SENT', 'DELIVERED', 'ACKED', 'ACK_REJECTED'));
