-- Files this service delivered over SFTP and the acknowledgement state of each. (direction, filename) is the
-- duplicate gate: the same name with the same checksum is a duplicate, different content is a conflict.
CREATE TABLE clearing.file_exchange (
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
CREATE INDEX file_exchange_awaiting_ack ON clearing.file_exchange (created_at) WHERE direction = 'OUT' AND status = 'SENT';
