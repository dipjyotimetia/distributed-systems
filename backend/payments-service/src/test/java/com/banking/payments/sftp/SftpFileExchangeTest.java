package com.banking.payments.sftp;

import com.banking.payments.sftp.SftpFileExchange.FileConflictException;
import com.banking.payments.sftp.SftpFileExchange.UploadResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SftpFileExchangeTest {
    @TempDir Path temp;
    private EmbeddedSftpServer server;
    private Path root;
    private SftpFileExchange exchange;

    @BeforeEach
    void start() throws IOException {
        root = Files.createDirectory(temp.resolve("root"));
        server = new EmbeddedSftpServer(root, temp.resolve("host.key"));
        exchange = new SftpFileExchange(server.settings(true, server.fingerprint()));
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
    void uploadsThroughAPartFileAndRenamesOnlyWhenComplete() throws Exception {
        try (var session = exchange.open()) {
            assertEquals(UploadResult.UPLOADED, session.upload("outbox", "pacs-1.xml", bytes("<Document/>")));
        }

        assertEquals("<Document/>", Files.readString(root.resolve("outbox/pacs-1.xml")));
        assertFalse(Files.exists(root.resolve("outbox/pacs-1.xml.part")));
        // Every byte went to the .part name; the final name was only ever the target of a rename.
        assertEquals(List.of("outbox/pacs-1.xml.part"), server.opened.stream().filter(name -> name.contains("pacs-1")).toList());
        assertEquals(List.of("outbox/pacs-1.xml.part -> outbox/pacs-1.xml"), server.renames);
    }

    @Test
    void identicalReuploadIsANoOpAndDifferentContentIsRefused() throws Exception {
        try (var session = exchange.open()) {
            session.upload("outbox", "pacs-1.xml", bytes("one"));
            server.opened.clear();
            server.renames.clear();

            assertEquals(UploadResult.ALREADY_PRESENT, session.upload("outbox", "pacs-1.xml", bytes("one")));
            assertThrows(FileConflictException.class, () -> session.upload("outbox", "pacs-1.xml", bytes("two")));
        }
        assertEquals("one", Files.readString(root.resolve("outbox/pacs-1.xml")));
        assertEquals(List.of(), server.opened, "no write was attempted for an existing name");
        assertEquals(List.of(), server.renames);
    }

    @Test
    void listingIgnoresPartTmpHiddenAndInvalidNames() throws Exception {
        Files.createDirectories(root.resolve("inbox"));
        Files.writeString(root.resolve("inbox/a.xml"), "a");
        Files.writeString(root.resolve("inbox/b.xml.part"), "partial");
        Files.writeString(root.resolve("inbox/c.tmp"), "tmp");
        Files.writeString(root.resolve("inbox/.hidden"), "h");
        Files.writeString(root.resolve("inbox/with space.xml"), "s");
        Files.createDirectories(root.resolve("inbox/subdir"));

        try (var session = exchange.open()) {
            assertEquals(List.of("a.xml"), session.list("inbox").stream().map(SftpFileExchange.RemoteFile::name).toList());
            assertEquals(List.of(), session.list("does-not-exist"));
        }
    }

    @Test
    void aCrashedUploadLeavesOnlyAPartFileAndTheRetrySucceeds() throws Exception {
        Files.createDirectories(root.resolve("outbox"));
        // What a crash mid-upload leaves behind: a truncated .part and no final file.
        Files.writeString(root.resolve("outbox/pacs-2.xml.part"), "<Docu");

        try (var session = exchange.open()) {
            assertFalse(session.exists("outbox", "pacs-2.xml"));
            assertEquals(List.of(), session.list("outbox"), "the half-written file is invisible to readers");

            assertEquals(UploadResult.UPLOADED, session.upload("outbox", "pacs-2.xml", bytes("<Document/>")));
            assertArrayEquals(bytes("<Document/>"), session.read("outbox", "pacs-2.xml", 1024));
        }
        assertFalse(Files.exists(root.resolve("outbox/pacs-2.xml.part")));
    }

    @Test
    void movesFilesAndAvoidsOverwritingAnExistingArchiveName() throws Exception {
        try (var session = exchange.open()) {
            session.upload("inbox", "s.xml", bytes("1"));
            assertEquals("s.xml", session.move("inbox", "s.xml", "archive/2026-11-20"));
            session.upload("inbox", "s.xml", bytes("2"));
            String second = session.move("inbox", "s.xml", "archive/2026-11-20");

            assertTrue(second.startsWith("s.xml."));
            assertEquals("1", Files.readString(root.resolve("archive/2026-11-20/s.xml")));
            assertEquals("2", Files.readString(root.resolve("archive/2026-11-20/" + second)));
            assertEquals(List.of(), session.list("inbox"));
        }
    }

    @Test
    void readEnforcesTheSizeLimit() throws Exception {
        try (var session = exchange.open()) {
            session.upload("inbox", "big.xml", new byte[2048]);
            assertThrows(IOException.class, () -> session.read("inbox", "big.xml", 1024));
            assertEquals(2048, session.read("inbox", "big.xml", 2048).length);
        }
    }

    @Test
    void refusesNamesThatCouldEscapeTheDirectory() throws Exception {
        try (var session = exchange.open()) {
            for (String name : new String[] {"../x.xml", "a/b.xml", ".hidden", "x.part", "", "a b"}) {
                assertThrows(IllegalArgumentException.class, () -> session.upload("outbox", name, bytes("x")), name);
                assertThrows(IllegalArgumentException.class, () -> session.read("inbox", name, 10), name);
            }
        }
        assertThrows(IllegalArgumentException.class, () -> new SftpSettings("h", 22, "u", "p", "SHA256:x", true,
                java.time.Duration.ofSeconds(1), java.time.Duration.ZERO, java.time.Duration.ZERO, "../etc", "o", "a", "r", "e"));
    }

    @Test
    void verifiesTheServerHostKeyUnlessToldNotToButNeverSilently() throws Exception {
        try (var wrong = new SftpFileExchange(server.settings(true, "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))) {
            assertThrows(IOException.class, wrong::open);
        }
        try (var pinned = new SftpFileExchange(server.settings(true, server.fingerprint()));
             var session = pinned.open()) {
            assertEquals(List.of(), session.list("inbox"));
        }
        try (var unverified = new SftpFileExchange(server.settings(false, ""));
             var session = unverified.open()) {
            assertEquals(List.of(), session.list("inbox"));
        }
        // Verification on without a fingerprint is a configuration error, not "accept anything".
        assertThrows(IllegalArgumentException.class, () -> server.settings(true, ""));
    }

    @Test
    void rejectsAWrongPassword() throws Exception {
        var settings = server.settings(true, server.fingerprint());
        var bad = new SftpSettings(settings.host(), settings.port(), settings.username(), "nope", settings.hostKeySha256(), true,
                settings.timeout(), settings.minFileAge(), settings.incompleteGrace(), "inbox", "outbox", "acks", "archive", "error");
        try (var client = new SftpFileExchange(bad)) {
            assertThrows(IOException.class, client::open);
        }
    }
}
