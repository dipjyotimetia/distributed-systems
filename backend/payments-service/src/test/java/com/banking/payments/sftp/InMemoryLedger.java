package com.banking.payments.sftp;

import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A ledger that mimics the database contract the processors rely on: claims are undone when the surrounding
 * transaction rolls back. The SQL implementation is covered by FileExchangePostgresTest.
 */
final class InMemoryLedger implements FileExchangeLedger {
    record Row(String sha256, String status, String detail) {}

    private Map<String, Row> rows = new LinkedHashMap<>();
    int commits;
    int rollbacks;

    private static String key(Direction direction, String filename) {
        return direction + ":" + filename;
    }

    Row row(Direction direction, String filename) {
        return rows.get(key(direction, filename));
    }

    @Override
    public boolean claim(Direction direction, String filename, String sha256, String status, String detail) {
        return rows.putIfAbsent(key(direction, filename), new Row(sha256, status, detail)) == null;
    }

    @Override
    public Optional<Entry> find(Direction direction, String filename) {
        return Optional.ofNullable(rows.get(key(direction, filename))).map(row -> new Entry(row.sha256(), row.status()));
    }

    @Override
    public void update(Direction direction, String filename, String status, String detail) {
        rows.computeIfPresent(key(direction, filename), (k, row) -> new Row(row.sha256(), status, detail));
    }

    @Override
    public List<String> awaitingAck(int limit) {
        var names = new ArrayList<String>();
        rows.forEach((key, row) -> {
            if (key.startsWith("OUT:") && row.status().equals("SENT") && names.size() < limit) names.add(key.substring(4));
        });
        return names;
    }

    TransactionTemplate transactions() {
        return new TransactionTemplate(new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object[1];
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
                ((Object[]) transaction)[0] = new LinkedHashMap<>(rows);
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                commits++;
            }

            @Override
            @SuppressWarnings("unchecked")
            protected void doRollback(DefaultTransactionStatus status) {
                rows = (Map<String, Row>) ((Object[]) status.getTransaction())[0];
                rollbacks++;
            }
        });
    }
}
