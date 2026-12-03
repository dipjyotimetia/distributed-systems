package com.banking.payments.sftp;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.kex.BuiltinDHFactories;
import org.apache.sshd.server.ServerBuilder;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.FileHandle;
import org.apache.sshd.sftp.server.Handle;
import org.apache.sshd.sftp.server.SftpEventListener;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.apache.sshd.server.session.ServerSession;

import java.io.IOException;
import java.nio.file.CopyOption;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** An in-process SFTP server rooted at a temporary directory, recording what clients do to it. */
final class EmbeddedSftpServer implements AutoCloseable {
    static final String USER = "bank";
    static final String PASSWORD = "test-password";

    /** Relative paths that a client opened for writing, in order. */
    final List<String> opened = new CopyOnWriteArrayList<>();
    /** "src -> dst" for every completed rename. */
    final List<String> renames = new CopyOnWriteArrayList<>();
    final Path root;
    private final SshServer server;
    private final String fingerprint;

    EmbeddedSftpServer(Path root, Path hostKey) throws IOException {
        this(root, hostKey, null);
    }

    /** @param serverKex when non-null, the only key-exchange algorithms the server offers (in order) */
    EmbeddedSftpServer(Path root, Path hostKey, List<String> serverKex) throws IOException {
        this.root = root;
        server = SshServer.setUpDefaultServer();
        if (serverKex != null) {
            server.setKeyExchangeFactories(serverKex.stream()
                    .map(name -> ServerBuilder.DH2KEX.apply(BuiltinDHFactories.fromFactoryName(name))).toList());
        }
        server.setPort(0);
        var keys = new SimpleGeneratorHostKeyProvider(hostKey);
        keys.setAlgorithm("RSA");
        server.setKeyPairProvider(keys);
        server.setPasswordAuthenticator((user, password, session) -> USER.equals(user) && PASSWORD.equals(password));
        server.setFileSystemFactory(new VirtualFileSystemFactory(root));
        var sftp = new SftpSubsystemFactory.Builder().build();
        sftp.addSftpEventListener(new SftpEventListener() {
            @Override
            public void open(ServerSession session, String remoteHandle, Handle localHandle) {
                if (localHandle instanceof FileHandle file
                        && file.getOpenOptions().contains(java.nio.file.StandardOpenOption.WRITE)) {
                    opened.add(relative(file.getFile()));
                }
            }

            @Override
            public void moved(ServerSession session, Path src, Path dst, java.util.Collection<CopyOption> opts, Throwable thrown) {
                if (thrown == null) renames.add(relative(src) + " -> " + relative(dst));
            }
        });
        server.setSubsystemFactories(List.of(sftp));
        server.start();
        PublicKey key = keys.loadKeys(null).iterator().next().getPublic();
        fingerprint = KeyUtils.getFingerPrint(key);
    }

    /** The server's view of a path is rooted at "/", not at the temporary directory. */
    private static String relative(Path path) {
        String text = path.toString();
        return text.startsWith("/") ? text.substring(1) : text;
    }

    int port() {
        return server.getPort();
    }

    String fingerprint() {
        return fingerprint;
    }

    SftpSettings settings(boolean verify, String fingerprint) {
        return new SftpSettings("127.0.0.1", port(), USER, PASSWORD, fingerprint, verify, Duration.ofSeconds(10),
                Duration.ZERO, Duration.ofMinutes(10), "inbox", "outbox", "acks", "archive", "error");
    }

    @Override
    public void close() throws IOException {
        server.stop(true);
    }
}
