-- Reconciliation evidence can now be a camt.053 statement as well as the fixed-width settlement file.
-- A bank's electronic sequence number is not unique across days or accounts, so uniqueness of the
-- sequence only applies to the fixed-width file that the clearing simulator numbers itself.
ALTER TABLE payments.reconciliation_run
    ADD COLUMN source text NOT NULL DEFAULT 'SETTLEMENT_FILE' CHECK (source IN ('SETTLEMENT_FILE', 'CAMT053'));
ALTER TABLE payments.reconciliation_run DROP CONSTRAINT reconciliation_run_file_sequence_key;
CREATE UNIQUE INDEX reconciliation_run_settlement_file_sequence
    ON payments.reconciliation_run (file_sequence) WHERE source = 'SETTLEMENT_FILE';

-- One row per file exchanged over SFTP. (direction, filename) is the duplicate gate: the same name with the
-- same checksum is a duplicate delivery, the same name with different content is a conflict.
CREATE TABLE payments.file_exchange (
    id uuid PRIMARY KEY,
    direction text NOT NULL CHECK (direction IN ('IN', 'OUT')),
    filename text NOT NULL CHECK (filename ~ '^[A-Za-z0-9._-]{1,200}$'),
    sha256 char(64) NOT NULL,
    status text NOT NULL CHECK (status IN ('PROCESSED', 'REJECTED', 'SENT', 'ACKED', 'ACK_REJECTED')),
    detail text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (direction, filename)
);
CREATE INDEX file_exchange_awaiting_ack ON payments.file_exchange (created_at) WHERE direction = 'OUT' AND status = 'SENT';
