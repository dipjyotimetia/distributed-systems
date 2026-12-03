package com.banking.payments.sftp;

import com.banking.payments.iso20022.Iso20022Exception;
import com.banking.payments.sftp.FileExchangeLedger.Direction;
import com.banking.payments.sftp.SftpInboundProcessor.InboundHandler;
import com.banking.payments.sftp.SftpInboundProcessor.InboundHandler.Disposition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SftpInboundProcessorTest {
    @TempDir Path temp;
    private EmbeddedSftpServer server;
    private Path root;
    private SftpFileExchange exchange;
    private final InMemoryLedger ledger = new InMemoryLedger();
    private volatile Duration skew = Duration.ZERO;
    private final Clock clock = new Clock() {
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.now().plus(skew); }
    };
    private final List<String> handled = new ArrayList<>();
    private SftpInboundProcessor processor;

    @BeforeEach
    void start() throws IOException {
        root = Files.createDirectory(temp.resolve("root"));
        server = new EmbeddedSftpServer(root, temp.resolve("host.key"));
        exchange = new SftpFileExchange(server.settings(true, server.fingerprint()));
        processor = new SftpInboundProcessor(exchange, ledger, ledger.transactions(), clock);
        Files.createDirectories(root.resolve("inbox"));
    }

    @AfterEach
    void stop() throws IOException {
        exchange.close();
        server.close();
    }

    private InboundHandler recording(Disposition disposition) {
        return (name, content) -> {
            handled.add(name);
            return disposition;
        };
    }

    private void drop(String name, String content) throws IOException {
        Files.writeString(root.resolve("inbox").resolve(name), content);
    }

    private List<String> listing(String dir) throws IOException {
        Path path = root.resolve(dir);
        if (!Files.exists(path)) return List.of();
        try (Stream<Path> files = Files.list(path)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    private String ack(String name) throws IOException {
        return Files.readString(root.resolve("acks").resolve(name));
    }

    private Path archiveDay() {
        return root.resolve("archive").resolve(clock.instant().atZone(ZoneOffset.UTC).toLocalDate().toString());
    }

    @Test
    void processesOnceThenAcknowledgesAndArchives() throws Exception {
        drop("camt-1.xml", "<statement/>");

        var summary = processor.poll(recording(Disposition.PROCESSED));

        assertEquals(new SftpInboundProcessor.Summary(1, 0, 0, 0, 0, 0), summary);
        assertEquals(List.of("camt-1.xml"), handled);
        assertEquals(List.of(), listing("inbox"));
        assertEquals(List.of("camt-1.xml"), Files.list(archiveDay()).map(p -> p.getFileName().toString()).toList());
        String sha = SftpFileExchange.sha256("<statement/>".getBytes(StandardCharsets.UTF_8));
        assertEquals("STATUS=ACCEPTED\nFILE=camt-1.xml\nSHA256=" + sha + "\n", ack("camt-1.xml.ack"));
        assertEquals("PROCESSED", ledger.row(Direction.IN, "camt-1.xml").status());
    }

    @Test
    void aRedeliveredIdenticalFileIsADuplicateAndIsNotProcessedAgain() throws Exception {
        drop("camt-1.xml", "<statement/>");
        processor.poll(recording(Disposition.PROCESSED));

        drop("camt-1.xml", "<statement/>");
        var summary = processor.poll(recording(Disposition.PROCESSED));

        assertEquals(1, summary.duplicates());
        assertEquals(List.of("camt-1.xml"), handled, "the business effect happened exactly once");
        assertEquals(List.of(), listing("inbox"));
        assertEquals(2, listing("archive/" + archiveDay().getFileName()).size(), "the duplicate is archived under a new name");
        assertTrue(ack("camt-1.xml.ack").startsWith("STATUS=ACCEPTED"), "the first acknowledgement is kept");
    }

    @Test
    void theSameNameWithDifferentContentIsAConflictAndIsQuarantined() throws Exception {
        drop("camt-1.xml", "<statement>one</statement>");
        processor.poll(recording(Disposition.PROCESSED));

        drop("camt-1.xml", "<statement>two</statement>");
        var summary = processor.poll(recording(Disposition.PROCESSED));

        assertEquals(1, summary.rejected());
        assertEquals(List.of("camt-1.xml"), handled);
        assertEquals(List.of("camt-1.xml"), listing("error"));
        String sha = SftpFileExchange.sha256("<statement>two</statement>".getBytes(StandardCharsets.UTF_8));
        String conflictAck = "camt-1.xml." + sha.substring(0, 8) + ".ack";
        assertTrue(ack(conflictAck).startsWith("STATUS=REJECTED"));
        assertEquals("PROCESSED", ledger.row(Direction.IN, "camt-1.xml").status(), "the original record is untouched");
    }

    @Test
    void partFilesAreNeverReadAndYoungFilesAreLeftAlone() throws Exception {
        drop("camt-2.xml.part", "<statem");
        var summary = processor.poll(recording(Disposition.PROCESSED));
        assertEquals(new SftpInboundProcessor.Summary(0, 0, 0, 0, 0, 0), summary);
        assertEquals(List.of(), handled);
        assertEquals(List.of("camt-2.xml.part"), listing("inbox"));

        // A sender that does not use .part: its file is skipped until it has been quiet for minFileAge.
        var settings = server.settings(true, server.fingerprint());
        try (var cautious = new SftpFileExchange(new SftpSettings(settings.host(), settings.port(), settings.username(),
                settings.password(), settings.hostKeySha256(), true, settings.timeout(), Duration.ofHours(1),
                settings.incompleteGrace(), "inbox", "outbox", "acks", "archive", "error"))) {
            drop("camt-3.xml", "<statement/>");
            var young = new SftpInboundProcessor(cautious, ledger, ledger.transactions(), clock)
                    .poll(recording(Disposition.PROCESSED));
            assertEquals(1, young.incomplete());
            assertEquals(List.of(), handled);
        }
    }

    @Test
    void aTruncatedFileWaitsThenIsQuarantinedAndALaterCompleteCopyStillWorks() throws Exception {
        InboundHandler strict = (name, content) -> {
            String text = new String(content, StandardCharsets.UTF_8);
            if (!text.endsWith("</Document>")) {
                throw new Iso20022Exception.NotWellFormed("truncated", null);
            }
            handled.add(name);
            return Disposition.PROCESSED;
        };
        drop("camt-4.xml", "<Document><Stm");

        var waiting = processor.poll(strict);
        assertEquals(1, waiting.incomplete());
        assertEquals(List.of("camt-4.xml"), listing("inbox"), "left in place so the sender can finish it");
        assertNull(ledger.row(Direction.IN, "camt-4.xml"), "an incomplete file leaves no ledger record");
        assertEquals(List.of(), listing("acks"));

        // The sender finishes writing: the same name now processes normally.
        drop("camt-4.xml", "<Document><Stmt/></Document>");
        assertEquals(1, processor.poll(strict).processed());
        assertEquals(List.of("camt-4.xml"), handled);

        // A file that never completes is quarantined once the grace period is over.
        drop("camt-5.xml", "<Document><Stm");
        skew = Duration.ofMinutes(11);
        var expired = processor.poll(strict);
        assertEquals(1, expired.rejected());
        assertEquals(List.of("camt-5.xml"), listing("error"));
        assertTrue(ack("camt-5.xml.ack").contains("never became a complete message"));
        assertNull(ledger.row(Direction.IN, "camt-5.xml"));

        // ... and the sender can still deliver the complete file under that name afterwards.
        drop("camt-5.xml", "<Document><Stmt/></Document>");
        assertEquals(1, processor.poll(strict).processed());
    }

    @Test
    void aDeferredFileStaysInTheInboxWithoutALedgerRow() throws Exception {
        drop("camt-6.xml", "<s/>");
        assertEquals(1, processor.poll(recording(Disposition.DEFER)).deferred());
        assertEquals(List.of("camt-6.xml"), listing("inbox"));
        assertNull(ledger.row(Direction.IN, "camt-6.xml"));

        assertEquals(1, processor.poll(recording(Disposition.PROCESSED)).processed());
        assertEquals(List.of(), listing("inbox"));
    }

    @Test
    void aRejectedFileIsRecordedAckedAndQuarantinedEvenOnRedelivery() throws Exception {
        InboundHandler rejecting = (name, content) -> {
            throw new Iso20022Exception("Invalid statement");
        };
        drop("camt-7.xml", "<s/>");
        assertEquals(1, processor.poll(rejecting).rejected());
        assertEquals(List.of("camt-7.xml"), listing("error"));
        assertTrue(ack("camt-7.xml.ack").startsWith("STATUS=REJECTED"));
        assertEquals("REJECTED", ledger.row(Direction.IN, "camt-7.xml").status());

        drop("camt-7.xml", "<s/>");
        assertEquals(1, processor.poll(recording(Disposition.PROCESSED)).rejected(), "known-bad content is not reprocessed");
        assertEquals(List.of(), handled);
        assertEquals(2, listing("error").size());
    }

    @Test
    void aTransientFailureLeavesTheFileForTheNextPoll() throws Exception {
        drop("camt-8.xml", "<s/>");
        InboundHandler failing = (name, content) -> {
            throw new IllegalStateException("database down");
        };
        var summary = processor.poll(failing);

        assertEquals(1, summary.failed());
        assertEquals(List.of("camt-8.xml"), listing("inbox"));
        assertNull(ledger.row(Direction.IN, "camt-8.xml"), "the claim rolled back with the failed handler");
        assertEquals(1, processor.poll(recording(Disposition.PROCESSED)).processed());
    }

    @Test
    void recoversWhenTheProcessDiedAfterCommitBeforeArchiving() throws Exception {
        drop("camt-9.xml", "<s/>");
        // State after a crash between the database commit and the remote clean-up.
        ledger.claim(Direction.IN, "camt-9.xml", SftpFileExchange.sha256("<s/>".getBytes(StandardCharsets.UTF_8)), "PROCESSED", null);

        var summary = processor.poll(recording(Disposition.PROCESSED));

        assertEquals(1, summary.duplicates());
        assertEquals(List.of(), handled);
        assertEquals(List.of(), listing("inbox"));
        assertNotNull(ack("camt-9.xml.ack"));
        assertFalse(ack("camt-9.xml.ack").isEmpty());
        // The acknowledgement repeats the original outcome; it must not say DUPLICATE for a file that was never acked.
        String sha = SftpFileExchange.sha256("<s/>".getBytes(StandardCharsets.UTF_8));
        assertEquals("STATUS=ACCEPTED\nFILE=camt-9.xml\nSHA256=" + sha + "\n", ack("camt-9.xml.ack"));
    }

    @Test
    void aFileThatAnotherPollerAlreadyArchivedIsNotAFailure() throws Exception {
        drop("camt-10.xml", "<s/>");
        // A second pod finishes the file (ack, archive) while this one is still inside its handler.
        InboundHandler racing = (name, content) -> {
            try {
                Files.createDirectories(root.resolve("archive/other"));
                Files.move(root.resolve("inbox").resolve(name), root.resolve("archive/other").resolve(name));
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
            return Disposition.PROCESSED;
        };

        var summary = processor.poll(racing);

        assertEquals(new SftpInboundProcessor.Summary(1, 0, 0, 0, 0, 0), summary);
        assertEquals("STATUS=ACCEPTED", ack("camt-10.xml.ack").lines().findFirst().orElseThrow());
    }
}
