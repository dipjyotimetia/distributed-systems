package com.banking.payments.sftp;

import com.banking.payments.clearing.SettlementFile;
import com.banking.payments.iso20022.Camt053;
import com.banking.payments.settlement.BusinessDay;
import com.banking.payments.settlement.SettlementExport;
import com.banking.payments.settlement.SettlementObjects;
import com.banking.payments.sftp.FileExchangeLedger.Direction;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The clearing simulator side: a closed business date is exported to S3 and to SFTP as camt.053 + settlement file. */
@EnabledIfEnvironmentVariable(named = "PAYMENTS_TEST_CLEARING_DB_URL", matches = ".+")
class SftpSettlementExportPostgresTest {
    @TempDir Path temp;

    @Test
    void exportsAfterAStorageOutageAndCollectsTheAcknowledgement() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("PAYMENTS_TEST_CLEARING_DB_URL"),
                System.getenv("PAYMENTS_DB_USER"), System.getenv("PAYMENTS_DB_PASSWORD"));
        Flyway.configure().dataSource(source).schemas("clearing").locations("classpath:db/clearing").load().migrate();
        var db = new JdbcTemplate(source);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        var calendar = new BusinessDay(ZoneOffset.UTC, LocalTime.of(17, 0));
        var date = calendar.latestClosed(Instant.now());
        reset(db);
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO clearing.instruction (payment_id, amount_minor, destination, reference) VALUES (?, 25, 'DEST00000001', 'C00000000001')", id);
        db.update("INSERT INTO clearing.reply (payment_id, kind, due_at) VALUES (?, 'SETTLED', ?)", id,
                calendar.end(date).minusSeconds(1).atOffset(ZoneOffset.UTC));

        Path root = Files.createDirectory(temp.resolve("root"));
        try (var server = new EmbeddedSftpServer(root, temp.resolve("host.key"));
             var exchange = new SftpFileExchange(server.settings(true, server.fingerprint()))) {
            var ledger = new JdbcFileExchangeLedger(db, "clearing");
            var sender = new SftpOutboundSender(exchange, ledger, transaction, Clock.systemUTC());
            @SuppressWarnings("unchecked")
            ObjectProvider<SftpOutboundSender> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(sender);
            var objects = mock(SettlementObjects.class);
            // S3 is down on the first run, so the export row stays pending and is retried.
            doThrow(new IllegalStateException("synthetic storage outage")).doNothing().when(objects).put(any(), any());
            var exporter = new SettlementExport(db, transaction, calendar, objects, provider, "inbox", "settlement",
                    "062000-000001", "camt053,settlement");

            assertThrows(IllegalStateException.class, exporter::export);
            exporter.export();

            byte[] payload = db.queryForObject("SELECT payload FROM clearing.settlement_export WHERE business_date = ?",
                    byte[].class, date);
            var file = SettlementFile.decode(payload);
            String stem = date.toString().replace("-", "") + "-" + "%06d".formatted(file.sequence());
            byte[] statement = Files.readAllBytes(root.resolve("inbox/camt053-" + stem + ".xml"));
            assertEquals(file, Camt053.parse(statement).toSettlementFile());
            assertArrayEquals(payload, Files.readAllBytes(root.resolve("settlement/settlement-" + stem + ".dat")));
            assertEquals("SENT", ledger.find(Direction.OUT, "camt053-" + stem + ".xml").orElseThrow().status());

            // The receiving side acknowledges; the next export cycle collects it.
            Files.createDirectories(root.resolve("acks"));
            Files.writeString(root.resolve("acks/camt053-" + stem + ".xml.ack"), "STATUS=ACCEPTED\n");
            exporter.export();
            assertEquals("ACKED", ledger.find(Direction.OUT, "camt053-" + stem + ".xml").orElseThrow().status());
            // The settlement file is never acknowledged, so it must not be waited for (it would crowd out camt acks).
            assertEquals("DELIVERED", ledger.find(Direction.OUT, "settlement-" + stem + ".dat").orElseThrow().status());
            assertEquals(java.util.List.of(), ledger.awaitingAck(10));
            assertEquals("DELIVERED", db.queryForObject("SELECT sftp_status FROM clearing.settlement_export WHERE business_date = ?",
                    String.class, date));
        } finally {
            reset(db);
        }
    }

    @Test
    void anSftpOutageDoesNotHoldBackTheS3UploadAndIsRetried() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("PAYMENTS_TEST_CLEARING_DB_URL"),
                System.getenv("PAYMENTS_DB_USER"), System.getenv("PAYMENTS_DB_PASSWORD"));
        Flyway.configure().dataSource(source).schemas("clearing").locations("classpath:db/clearing").load().migrate();
        var db = new JdbcTemplate(source);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        var calendar = new BusinessDay(ZoneOffset.UTC, LocalTime.of(17, 0));
        var date = calendar.latestClosed(Instant.now());
        reset(db);
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO clearing.instruction (payment_id, amount_minor, destination, reference) VALUES (?, 25, 'DEST00000001', 'C00000000001')", id);
        db.update("INSERT INTO clearing.reply (payment_id, kind, due_at) VALUES (?, 'SETTLED', ?)", id,
                calendar.end(date).minusSeconds(1).atOffset(ZoneOffset.UTC));
        try {
            var sender = mock(SftpOutboundSender.class);
            when(sender.send(any(), any(), any())).thenThrow(new java.io.IOException("synthetic SFTP outage"));
            @SuppressWarnings("unchecked")
            ObjectProvider<SftpOutboundSender> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(sender);
            var objects = mock(SettlementObjects.class);
            var exporter = new SettlementExport(db, transaction, calendar, objects, provider, "inbox", "settlement",
                    "062000-000001", "camt053,settlement");

            exporter.export(); // does not throw: the outage is logged and retried

            assertEquals(1, org.mockito.Mockito.mockingDetails(objects).getInvocations().stream()
                    .filter(call -> call.getMethod().getName().equals("put")).count(), "S3 got the export despite the outage");
            assertEquals("PENDING", db.queryForObject("SELECT sftp_status FROM clearing.settlement_export WHERE business_date = ?",
                    String.class, date));
            assertTrue(db.queryForObject("SELECT uploaded_at IS NOT NULL FROM clearing.settlement_export WHERE business_date = ?",
                    Boolean.class, date), "S3 progress is recorded");

            // SFTP comes back: the next cycle delivers it without another S3 upload.
            org.mockito.Mockito.reset(sender);
            exporter.export();
            assertEquals("DELIVERED", db.queryForObject("SELECT sftp_status FROM clearing.settlement_export WHERE business_date = ?",
                    String.class, date));
            org.mockito.Mockito.verify(sender).send(any(), org.mockito.ArgumentMatchers.startsWith("camt053-"), any());
            org.mockito.Mockito.verify(sender).sendWithoutAck(any(), org.mockito.ArgumentMatchers.startsWith("settlement-"), any());
            assertEquals(1, org.mockito.Mockito.mockingDetails(objects).getInvocations().stream()
                    .filter(call -> call.getMethod().getName().equals("put")).count());
        } finally {
            reset(db);
        }
    }

    /** Leaves the disposable clearing database as ClearingExportPostgresTest expects to find it. */
    private static void reset(JdbcTemplate db) {
        db.execute("DELETE FROM clearing.file_exchange");
        db.execute("DELETE FROM clearing.settlement_export");
        db.execute("DELETE FROM clearing.reply");
        db.execute("DELETE FROM clearing.instruction");
        db.execute("ALTER SEQUENCE clearing.settlement_sequence RESTART");
    }
}
