package com.banking.payments.sftp;

import org.apache.sshd.common.kex.BuiltinDHFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SftpKexTest {
    @TempDir Path temp;

    private static SftpSettings withKex(SftpSettings base, String kex) {
        return new SftpSettings(base.host(), base.port(), base.username(), base.password(), base.hostKeySha256(),
                base.verifyHostKey(), base.timeout(), base.minFileAge(), base.incompleteGrace(), base.inboxDir(),
                base.outboxDir(), base.ackDir(), base.archiveDir(), base.errorDir(), kex);
    }

    @Test
    void defaultOrderPrefersHybridPostQuantumThenClassical() {
        assertEquals("mlkem768x25519-sha256", SftpKex.DEFAULT.get(0));
        assertEquals("sntrup761x25519-sha512", SftpKex.DEFAULT.get(1));
        assertEquals("sntrup761x25519-sha512@openssh.com", SftpKex.DEFAULT.get(2));
        assertEquals("curve25519-sha256", SftpKex.DEFAULT.get(3));
        int lastPq = 2;
        for (int i = 0; i < SftpKex.DEFAULT.size(); i++) {
            assertEquals(i <= lastPq, SftpKex.isPostQuantum(SftpKex.DEFAULT.get(i)), SftpKex.DEFAULT.get(i));
        }
        assertEquals(SftpKex.DEFAULT, SftpKex.names(""));
        assertEquals(SftpKex.DEFAULT, SftpKex.names(null));
    }

    @Test
    void everyDefaultNameIsAKnownAlgorithm() {
        for (String name : SftpKex.DEFAULT) {
            assertTrue(BuiltinDHFactories.fromFactoryName(name) != null, name);
        }
    }

    @Test
    void clientOffersThePostQuantumAlgorithmsFirst() throws Exception {
        try (var server = new EmbeddedSftpServer(Files.createDirectory(temp.resolve("root")), temp.resolve("host.key"));
             var exchange = new SftpFileExchange(server.settings(false, ""))) {
            List<String> offered = exchange.offeredKex();
            assertEquals("mlkem768x25519-sha256", offered.get(0));
            assertTrue(offered.indexOf("sntrup761x25519-sha512") < offered.indexOf("curve25519-sha256"));
            assertTrue(offered.contains("curve25519-sha256"), "classical fallback must remain");
        }
    }

    @Test
    void settingOverridesTheOrderAndTrimsWhitespace() throws Exception {
        try (var server = new EmbeddedSftpServer(Files.createDirectory(temp.resolve("root")), temp.resolve("host.key"));
             var exchange = new SftpFileExchange(withKex(server.settings(false, ""),
                     " curve25519-sha256 , ecdh-sha2-nistp256 "))) {
            assertEquals(List.of("curve25519-sha256", "ecdh-sha2-nistp256"), exchange.offeredKex());
        }
    }

    @Test
    void unknownAlgorithmFailsAtStartupWithAClearMessage() throws Exception {
        try (var server = new EmbeddedSftpServer(Files.createDirectory(temp.resolve("root")), temp.resolve("host.key"))) {
            var failure = assertThrows(IllegalArgumentException.class, () -> withKex(server.settings(false, ""),
                    "curve25519-sha256,not-a-kex"));
            assertTrue(failure.getMessage().contains("not-a-kex"), failure.getMessage());
            assertTrue(failure.getMessage().contains("SFTP_KEX_ALGORITHMS"), failure.getMessage());
        }
    }

    @Test
    void negotiatesTheHybridWhenTheServerOffersIt() throws Exception {
        try (var server = new EmbeddedSftpServer(Files.createDirectory(temp.resolve("root")), temp.resolve("host.key"),
                List.of("mlkem768x25519-sha256", "curve25519-sha256"));
             var exchange = new SftpFileExchange(server.settings(true, server.fingerprint()));
             var session = exchange.open()) {
            assertEquals("mlkem768x25519-sha256", session.negotiatedKex());
        }
    }

    @Test
    void fallsBackToClassicalWhenTheServerHasNoPostQuantum() throws Exception {
        try (var server = new EmbeddedSftpServer(Files.createDirectory(temp.resolve("root")), temp.resolve("host.key"),
                List.of("curve25519-sha256"));
             var exchange = new SftpFileExchange(server.settings(true, server.fingerprint()));
             var session = exchange.open()) {
            assertEquals("curve25519-sha256", session.negotiatedKex());
        }
    }

    @Test
    void negotiatesSntrupWhenThatIsAllTheServerOffers() throws Exception {
        try (var server = new EmbeddedSftpServer(Files.createDirectory(temp.resolve("root")), temp.resolve("host.key"),
                List.of("sntrup761x25519-sha512", "curve25519-sha256"));
             var exchange = new SftpFileExchange(server.settings(true, server.fingerprint()));
             var session = exchange.open()) {
            assertEquals("sntrup761x25519-sha512", session.negotiatedKex());
        }
    }
}
