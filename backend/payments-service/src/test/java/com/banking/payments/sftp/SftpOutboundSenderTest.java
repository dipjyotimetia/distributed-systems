package com.banking.payments.sftp;

import com.banking.payments.sftp.FileExchangeLedger.Direction;
import com.banking.payments.sftp.SftpOutboundSender.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SftpOutboundSenderTest {
    @TempDir Path temp;
    private EmbeddedSftpServer server;
    private Path root;
    private SftpFileExchange exchange;
    private final InMemoryLedger ledger = new InMemoryLedger();
    private SftpOutboundSender sender;

    @BeforeEach
    void start() throws IOException {
        root = Files.createDirectory(temp.resolve("root"));
        server = new EmbeddedSftpServer(root, temp.resolve("host.key"));
        exchange = new SftpFileExchange(server.settings(true, server.fingerprint()));
        sender = new SftpOutboundSender(exchange, ledger, ledger.transactions(), Clock.systemUTC());
    }

    @AfterEach
    void stop() throws IOException {
        exchange.close();
        server.close();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void sendsOnceAndTreatsAnIdenticalResendAsADuplicate() throws Exception {
        assertEquals(Result.SENT, sender.send("outbox", "settlement-1.dat", bytes("one")));
        assertEquals(Result.DUPLICATE, sender.send("outbox", "settlement-1.dat", bytes("one")));

        assertEquals("one", Files.readString(root.resolve("outbox/settlement-1.dat")));
        assertEquals("SENT", ledger.row(Direction.OUT, "settlement-1.dat").status());
        assertEquals(1, server.renames.size(), "only one upload reached the server");
    }

    @Test
    void filesWithoutAnAcknowledgementAreNeverAwaited() throws Exception {
        assertEquals(Result.SENT, sender.sendWithoutAck("settlement", "settlement-1.dat", bytes("one")));
        assertEquals(Result.DUPLICATE, sender.sendWithoutAck("settlement", "settlement-1.dat", bytes("one")));
        sender.send("inbox", "camt053-1.xml", bytes("<s/>"));

        assertEquals("DELIVERED", ledger.row(Direction.OUT, "settlement-1.dat").status());
        assertEquals(List.of("camt053-1.xml"), ledger.awaitingAck(100));
        // Many unacknowledged settlement files cannot crowd the camt.053 acknowledgement out of the batch.
        for (int i = 2; i < 150; i++) ledger.claim(Direction.OUT, "settlement-" + i + ".dat", "0".repeat(64), "DELIVERED", "settlement");
        assertEquals(List.of("camt053-1.xml"), ledger.awaitingAck(100));
    }

    @Test
    void refusesToReuseANameForDifferentContent() throws Exception {
        sender.send("outbox", "settlement-1.dat", bytes("one"));

        var conflict = assertThrows(SftpFileExchange.FileConflictException.class,
                () -> sender.send("outbox", "settlement-1.dat", bytes("two")));
        assertTrue(conflict.getMessage().contains("different content"));
        assertEquals("one", Files.readString(root.resolve("outbox/settlement-1.dat")));
    }

    @Test
    void aFailedUploadRecordsNothingSoTheRetryIsNotAMistakenDuplicate() throws Exception {
        var settings = server.settings(true, server.fingerprint());
        var unreachable = new SftpFileExchange(new SftpSettings("127.0.0.1", 1, settings.username(), settings.password(),
                settings.hostKeySha256(), true, java.time.Duration.ofSeconds(2), settings.minFileAge(),
                settings.incompleteGrace(), "inbox", "outbox", "acks", "archive", "error"));
        try (unreachable) {
            var broken = new SftpOutboundSender(unreachable, ledger, ledger.transactions(), Clock.systemUTC());
            assertThrows(IOException.class, () -> broken.send("outbox", "settlement-2.dat", bytes("x")));
        }
        assertNull(ledger.row(Direction.OUT, "settlement-2.dat"));

        assertEquals(Result.SENT, sender.send("outbox", "settlement-2.dat", bytes("x")));
    }

    @Test
    void collectsAcceptedAndRejectedAcknowledgementsAndArchivesThem() throws Exception {
        sender.send("outbox", "a.dat", bytes("a"));
        sender.send("outbox", "b.dat", bytes("b"));
        sender.send("outbox", "c.dat", bytes("c"));
        Files.createDirectories(root.resolve("acks"));
        Files.writeString(root.resolve("acks/a.dat.ack"), "STATUS=ACCEPTED\nFILE=a.dat\n");
        Files.writeString(root.resolve("acks/b.dat.ack"), "STATUS=REJECTED\nFILE=b.dat\nDETAIL=bad\n");
        Files.writeString(root.resolve("acks/c.dat.ack"), "garbage");

        assertEquals(2, sender.collectAcknowledgements(10));

        assertEquals("ACKED", ledger.row(Direction.OUT, "a.dat").status());
        assertEquals("ACK_REJECTED", ledger.row(Direction.OUT, "b.dat").status());
        assertEquals("SENT", ledger.row(Direction.OUT, "c.dat").status(), "an unreadable acknowledgement is retried");
        try (var files = Files.list(root.resolve("acks"))) {
            assertEquals(List.of("c.dat.ack"), files.map(p -> p.getFileName().toString()).toList());
        }
        assertEquals(0, sender.collectAcknowledgements(10), "nothing new to collect");
        assertFalse(Files.exists(root.resolve("acks/a.dat.ack")));
    }

    @Test
    void waitsQuietlyForAcknowledgementsThatHaveNotArrived() throws Exception {
        sender.send("outbox", "a.dat", bytes("a"));
        assertEquals(0, sender.collectAcknowledgements(10));
        assertEquals("SENT", ledger.row(Direction.OUT, "a.dat").status());
    }
}
