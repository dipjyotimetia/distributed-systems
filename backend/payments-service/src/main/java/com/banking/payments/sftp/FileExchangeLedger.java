package com.banking.payments.sftp;

import java.util.List;
import java.util.Optional;

/**
 * Record of every file exchanged over SFTP, keyed by direction and file name with the content checksum
 * alongside. This is the duplicate gate: the same name and checksum is a duplicate delivery, the same name
 * with a different checksum is a conflict.
 */
public interface FileExchangeLedger {
    enum Direction { IN, OUT }

    record Entry(String sha256, String status) {}

    /** Inserts the row; false means a row for that direction and name already exists. */
    boolean claim(Direction direction, String filename, String sha256, String status, String detail);

    Optional<Entry> find(Direction direction, String filename);

    void update(Direction direction, String filename, String status, String detail);

    /** Names of OUT files that have been sent and not yet acknowledged, oldest first. */
    List<String> awaitingAck(int limit);
}
