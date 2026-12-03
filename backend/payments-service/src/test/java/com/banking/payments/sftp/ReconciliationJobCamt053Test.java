package com.banking.payments.sftp;

import com.banking.payments.PaymentsApplication;
import com.banking.payments.clearing.ClearingRecord;
import com.banking.payments.clearing.SettlementFile;
import com.banking.payments.iso20022.Camt053;
import com.banking.payments.settlement.ReconciliationJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The reconciliation batch job as Kubernetes/Compose run it, with RECONCILIATION_SOURCE=camt053-sftp. */
@EnabledIfEnvironmentVariable(named = "PAYMENTS_DB_URL", matches = ".+")
class ReconciliationJobCamt053Test {
    @TempDir Path temp;

    private SpringApplicationBuilder job(String... extra) {
        var properties = new java.util.ArrayList<>(List.of("SETTLEMENT_BUCKET=unused", "AWS_REGION=ap-southeast-2",
                "AWS_ACCESS_KEY_ID=unused", "AWS_SECRET_ACCESS_KEY=unused"));
        properties.addAll(List.of(extra));
        return new SpringApplicationBuilder(PaymentsApplication.class).web(WebApplicationType.NONE)
                .profiles("reconciliation").properties(properties.toArray(String[]::new));
    }

    @Test
    void pollsTheInboxAndReconcilesTheStatement() throws Exception {
        LocalDate date = LocalDate.of(1700, 1, 1).plusDays(ThreadLocalRandom.current().nextInt(1, 30_000));
        byte[] statement = Camt053.build(new SettlementFile(date, 9, List.of(
                new ClearingRecord(ClearingRecord.Kind.SETTLED, UUID.randomUUID(), 25, "C00000000001"))),
                Instant.parse("2026-11-20T06:00:00Z"), "062000-000001");
        Path root = Files.createDirectory(temp.resolve("root"));
        try (var server = new EmbeddedSftpServer(root, temp.resolve("host.key"))) {
            Files.write(Files.createDirectories(root.resolve("inbox")).resolve("camt053-" + date + ".xml"), statement);

            try (var context = job("RECONCILIATION_SOURCE=camt053-sftp", "sftp.enabled=true", "SFTP_HOST=127.0.0.1",
                    "SFTP_PORT=" + server.port(), "SFTP_USERNAME=" + EmbeddedSftpServer.USER,
                    "SFTP_PASSWORD=" + EmbeddedSftpServer.PASSWORD, "SFTP_HOST_KEY_SHA256=" + server.fingerprint(),
                    "SFTP_MIN_FILE_AGE=PT0S").run()) {
                context.getBean(ReconciliationJob.class).run();

                var db = context.getBean(JdbcTemplate.class);
                assertEquals("CAMT053", db.queryForObject(
                        "SELECT source FROM payments.reconciliation_run WHERE business_date = ?", String.class, date));
                assertEquals(List.of("MISSING_PAYMENT"), db.queryForList(
                        "SELECT outcome FROM payments.reconciliation_result WHERE business_date = ?", String.class, date));
                assertTrue(Files.exists(root.resolve("acks/camt053-" + date + ".xml.ack")));
                assertFalse(Files.exists(root.resolve("inbox/camt053-" + date + ".xml")));
            }
        }
    }

    @Test
    void refusesToRunWithoutSftpEnabled() {
        try (var context = job("RECONCILIATION_SOURCE=camt053-sftp").run()) {
            assertThrows(IllegalStateException.class, () -> context.getBean(ReconciliationJob.class).run());
        }
    }

    @Test
    void rejectsAnUnknownSource() {
        assertThrows(Exception.class, () -> job("RECONCILIATION_SOURCE=carrier-pigeon").run().close());
    }
}
