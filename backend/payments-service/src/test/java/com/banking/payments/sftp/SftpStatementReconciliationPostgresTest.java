package com.banking.payments.sftp;

import com.banking.payments.clearing.ClearingRecord;
import com.banking.payments.clearing.SettlementFile;
import com.banking.payments.iso20022.Camt053;
import com.banking.payments.settlement.BusinessDay;
import com.banking.payments.settlement.Reconciliation;
import com.banking.payments.sftp.FileExchangeLedger.Direction;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whole inbound path against real Postgres and an embedded SFTP server: statement file -> duplicate gate ->
 * camt.053 parse -> Reconciliation -> acknowledgement -> archive.
 */
@EnabledIfEnvironmentVariable(named = "PAYMENTS_DB_URL", matches = ".+")
class SftpStatementReconciliationPostgresTest {
    @TempDir Path temp;

    private static ClearingRecord settled(UUID id, long cents, String reference) {
        return new ClearingRecord(ClearingRecord.Kind.SETTLED, id, cents, reference);
    }

    private static void payment(JdbcTemplate db, UUID id, long cents, String status, LocalDate settled) {
        db.update("""
                INSERT INTO payments.payment (id, customer_id, idempotency_key, account_id, destination, amount_minor,
                                              status, reserved_at, settlement_business_date)
                VALUES (?, 71, ?, 10, 'DEST00000001', ?, ?, now(), ?)
                """, id, id.toString(), cents, status, settled);
    }

    @Test
    void reconcilesAStatementFromSftpExactlyOnce() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("PAYMENTS_DB_URL"), System.getenv("PAYMENTS_DB_USER"),
                System.getenv("PAYMENTS_DB_PASSWORD"));
        Flyway.configure().dataSource(source).schemas("payments").createSchemas(true)
                .locations("classpath:db/migration").load().migrate();
        var db = new JdbcTemplate(source);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        var reconciliation = new Reconciliation(db);
        var calendar = new BusinessDay(ZoneOffset.UTC, LocalTime.of(17, 0));

        LocalDate date = LocalDate.of(1800, 1, 1).plusDays(ThreadLocalRandom.current().nextInt(1, 30_000));
        LocalDate otherDate = date.plusDays(40_000);
        UUID matched = UUID.randomUUID();
        UUID mismatched = UUID.randomUUID();
        UUID missingRecord = UUID.randomUUID();
        UUID unknown = UUID.randomUUID();
        payment(db, matched, 25, "SUBMITTED", null);
        payment(db, mismatched, 26, "SUBMITTED", null);
        payment(db, missingRecord, 30, "SETTLED", date);
        byte[] statement = Camt053.build(new SettlementFile(date, 5, List.of(settled(matched, 25, "C00000000001"),
                settled(mismatched, 25, "C00000000002"), settled(unknown, 25, "C00000000003"))),
                Instant.parse("2026-11-20T06:00:00Z"), "062000-000001");
        String name = "camt053-" + date.toString().replace("-", "") + "-000005.xml";

        Path root = Files.createDirectory(temp.resolve("root"));
        try (var server = new EmbeddedSftpServer(root, temp.resolve("host.key"));
             var exchange = new SftpFileExchange(server.settings(true, server.fingerprint()))) {
            var ledger = new JdbcFileExchangeLedger(db, "payments");
            var processor = new SftpInboundProcessor(exchange, ledger, transaction, Clock.systemUTC());
            var handler = new Camt053StatementHandler(reconciliation, calendar, Clock.systemUTC(), "062000-000001");
            Path inbox = Files.createDirectories(root.resolve("inbox"));

            Files.write(inbox.resolve(name), statement);
            var first = processor.poll(handler);

            assertEquals(1, first.processed(), first.toString());
            assertEquals(List.of("MATCHED", "AMOUNT_MISMATCH", "MISSING_PAYMENT", "MISSING_RECORD"), db.queryForList("""
                    SELECT outcome FROM payments.reconciliation_result WHERE business_date = ? ORDER BY record_number
                    """, String.class, date));
            assertEquals("CAMT053", db.queryForObject("SELECT source FROM payments.reconciliation_run WHERE business_date = ?",
                    String.class, date));
            assertEquals(5, db.queryForObject("SELECT file_sequence FROM payments.reconciliation_run WHERE business_date = ?",
                    Integer.class, date));
            assertEquals(1, db.queryForObject("""
                    SELECT count(*) FROM payments.clearing_inbox WHERE payment_id = ? AND kind = 'SETTLED' AND business_date = ?
                    """, Integer.class, matched, date));
            assertEquals("PROCESSED", ledger.find(Direction.IN, name).orElseThrow().status());
            assertTrue(Files.readString(root.resolve("acks/" + name + ".ack")).startsWith("STATUS=ACCEPTED"));
            assertFalse(Files.exists(inbox.resolve(name)));

            // The bank sends the identical file again: acknowledged as a duplicate, nothing reconciled twice.
            Files.write(inbox.resolve(name), statement);
            assertEquals(1, processor.poll(handler).duplicates());
            assertEquals(4, db.queryForObject("SELECT count(*) FROM payments.reconciliation_result WHERE business_date = ?",
                    Integer.class, date));

            // A different statement for an already reconciled date is quarantined and changes nothing.
            byte[] other = Camt053.build(new SettlementFile(date, 6, List.of()), Instant.parse("2026-11-20T07:00:00Z"), "062000-000001");
            Files.write(inbox.resolve("camt053-other-" + date + ".xml"), other);
            var rejected = processor.poll(handler);
            assertEquals(1, rejected.rejected(), rejected.toString());
            assertTrue(Files.exists(root.resolve("error/camt053-other-" + date + ".xml")));
            assertEquals(5, db.queryForObject("SELECT file_sequence FROM payments.reconciliation_run WHERE business_date = ?",
                    Integer.class, date));

            // A bank's sequence number may repeat on another day (only the fixed-width file's is unique).
            Files.write(inbox.resolve("camt053-day2-" + date + ".xml"), Camt053.build(new SettlementFile(otherDate, 5, List.of()),
                    Instant.parse("2026-11-21T06:00:00Z"), "062000-000001"));
            var day2 = processor.poll(handler);
            assertEquals(1, day2.processed(), day2.toString());

            // The JDBC ledger refuses an unsafe name outright (the table has a CHECK constraint too).
            assertThrows(Exception.class, () -> ledger.claim(Direction.IN, "../x", "0".repeat(64), "PROCESSED", null));
        }
    }

    @Test
    void jdbcLedgerKeepsOneRowPerDirectionAndName() {
        var source = new DriverManagerDataSource(System.getenv("PAYMENTS_DB_URL"), System.getenv("PAYMENTS_DB_USER"),
                System.getenv("PAYMENTS_DB_PASSWORD"));
        Flyway.configure().dataSource(source).schemas("payments").createSchemas(true)
                .locations("classpath:db/migration").load().migrate();
        var ledger = new JdbcFileExchangeLedger(new JdbcTemplate(source), "payments");
        String name = "ledger-" + UUID.randomUUID() + ".dat";
        String sha = "a".repeat(64);

        assertTrue(ledger.claim(Direction.OUT, name, sha, "SENT", "outbox"));
        assertFalse(ledger.claim(Direction.OUT, name, "b".repeat(64), "SENT", "outbox"));
        assertTrue(ledger.claim(Direction.IN, name, "b".repeat(64), "PROCESSED", null), "directions are independent");
        assertEquals(sha, ledger.find(Direction.OUT, name).orElseThrow().sha256());
        assertTrue(ledger.awaitingAck(10_000).contains(name));

        ledger.update(Direction.OUT, name, "ACKED", null);
        assertEquals("ACKED", ledger.find(Direction.OUT, name).orElseThrow().status());
        assertFalse(ledger.awaitingAck(10_000).contains(name));
        assertThrows(IllegalArgumentException.class, () -> new JdbcFileExchangeLedger(new JdbcTemplate(source), "public"));
    }
}
