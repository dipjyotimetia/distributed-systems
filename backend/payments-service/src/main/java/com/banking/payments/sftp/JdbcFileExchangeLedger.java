package com.banking.payments.sftp;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Database record of every file exchanged over SFTP, keyed by direction and file name with the content
 * checksum alongside. The table lives in the owning service's own schema ({@code payments} or
 * {@code clearing}); the schema name is fixed at construction and never comes from input.
 */
public final class JdbcFileExchangeLedger implements FileExchangeLedger {
    private final JdbcTemplate db;
    private final String table;

    public JdbcFileExchangeLedger(JdbcTemplate db, String schema) {
        if (!"payments".equals(schema) && !"clearing".equals(schema)) throw new IllegalArgumentException("Unknown schema");
        this.db = db;
        this.table = schema + ".file_exchange";
    }

    /** Inserts the row; false means a row for that direction and name already exists. */
    @Override
    public boolean claim(Direction direction, String filename, String sha256, String status, String detail) {
        return db.update("INSERT INTO " + table + " (id, direction, filename, sha256, status, detail) "
                + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (direction, filename) DO NOTHING",
                UUID.randomUUID(), direction.name(), filename, sha256, status, detail) == 1;
    }

    @Override
    public Optional<Entry> find(Direction direction, String filename) {
        return db.query("SELECT sha256, status FROM " + table + " WHERE direction = ? AND filename = ?",
                (row, index) -> new Entry(row.getString(1).trim(), row.getString(2)), direction.name(), filename)
                .stream().findFirst();
    }

    @Override
    public void update(Direction direction, String filename, String status, String detail) {
        db.update("UPDATE " + table + " SET status = ?, detail = ?, updated_at = clock_timestamp() "
                + "WHERE direction = ? AND filename = ?", status, detail, direction.name(), filename);
    }

    @Override
    public List<String> awaitingAck(int limit) {
        return db.queryForList("SELECT filename FROM " + table
                + " WHERE direction = 'OUT' AND status = 'SENT' ORDER BY created_at LIMIT ?", String.class, limit);
    }
}
