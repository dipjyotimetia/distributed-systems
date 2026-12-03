package com.banking.payments.sftp;

import jakarta.annotation.PreDestroy;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.kex.KexProposalOption;
import org.apache.sshd.common.kex.KeyExchangeFactory;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * SFTP file transfer over Apache MINA SSHD. Each {@link Session} is one connection; callers open one per
 * poll. Remote names are restricted to {@value #NAME_PATTERN}, which also rules out path traversal.
 *
 * <p>Uploads are atomic for readers: the bytes go to {@code name.part} and only a complete, size-checked
 * file is renamed to {@code name}. A reader therefore never sees a final name that is still being written;
 * a leftover {@code .part} from a crashed upload is ignored by listings and overwritten by the retry.
 *
 * <p>Only the {@code clearing} (simulator) and {@code reconciliation} (job) profiles create this bean, so the
 * API and worker pods never need the SFTP credentials even when {@code SFTP_ENABLED} is set in a shared
 * ConfigMap.
 */
@Component
@Profile("clearing | reconciliation")
@ConditionalOnProperty(name = "sftp.enabled", havingValue = "true")
public class SftpFileExchange implements AutoCloseable {
    public static final String NAME_PATTERN = "[A-Za-z0-9][A-Za-z0-9._-]{0,199}";
    private static final Pattern NAME = Pattern.compile(NAME_PATTERN);
    private static final String PART = ".part";
    private static final Logger LOG = LoggerFactory.getLogger(SftpFileExchange.class);

    private final SftpSettings settings;
    private final SshClient client;

    @Autowired
    public SftpFileExchange(@Value("${SFTP_HOST}") String host,
                            @Value("${SFTP_PORT:22}") int port,
                            @Value("${SFTP_USERNAME}") String username,
                            @Value("${SFTP_PASSWORD}") String password,
                            @Value("${SFTP_HOST_KEY_SHA256:}") String hostKey,
                            @Value("${SFTP_VERIFY_HOST_KEY:true}") boolean verifyHostKey,
                            @Value("${SFTP_MIN_FILE_AGE:PT5S}") Duration minFileAge,
                            @Value("${SFTP_INCOMPLETE_GRACE:PT10M}") Duration incompleteGrace,
                            @Value("${SFTP_INBOX_DIR:inbox}") String inbox,
                            @Value("${SFTP_OUTBOX_DIR:outbox}") String outbox,
                            @Value("${SFTP_ACK_DIR:acks}") String acks,
                            @Value("${SFTP_ARCHIVE_DIR:archive}") String archive,
                            @Value("${SFTP_ERROR_DIR:error}") String error,
                            @Value("${SFTP_KEX_ALGORITHMS:}") String kexAlgorithms) {
        this(new SftpSettings(host, port, username, password, hostKey, verifyHostKey, Duration.ofSeconds(15),
                minFileAge, incompleteGrace, inbox, outbox, acks, archive, error, kexAlgorithms));
    }

    public SftpFileExchange(SftpSettings settings) {
        this.settings = settings;
        this.client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier((session, address, key) ->
                !settings.verifyHostKey() || fingerprintMatches(KeyUtils.getFingerPrint(key), settings.hostKeySha256()));
        client.setKeyExchangeFactories(SftpKex.factories(settings.kexAlgorithms()));
        if (offeredKex().stream().noneMatch(SftpKex::isPostQuantum)) {
            LOG.warn("SFTP client offers no post-quantum key exchange (check SFTP_KEX_ALGORITHMS and that BouncyCastle is on the classpath)");
        }
        client.start();
    }

    /** The key-exchange algorithm names this client offers, in preference order. */
    List<String> offeredKex() {
        return client.getKeyExchangeFactories().stream().map(KeyExchangeFactory::getName).toList();
    }

    public SftpSettings settings() {
        return settings;
    }

    static boolean fingerprintMatches(String actual, String expected) {
        return MessageDigest.isEqual(strip(actual).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                strip(expected).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String strip(String fingerprint) {
        return fingerprint == null ? "" : fingerprint.replaceAll("=+$", "");
    }

    public Session open() throws IOException {
        ClientSession session = client.connect(settings.username(), settings.host(), settings.port())
                .verify(settings.timeout()).getSession();
        try {
            session.addPasswordIdentity(settings.password());
            session.auth().verify(settings.timeout());
            String kex = session.getNegotiatedKexParameter(KexProposalOption.ALGORITHMS);
            if (SftpKex.isPostQuantum(kex)) {
                LOG.info("SFTP {}:{} negotiated post-quantum hybrid key exchange {}", settings.host(), settings.port(), kex);
            } else {
                LOG.info("SFTP {}:{} negotiated classical (not post-quantum) key exchange {}", settings.host(), settings.port(), kex);
            }
            return new Session(session, SftpClientFactory.instance().createSftpClient(session));
        } catch (IOException | RuntimeException failure) {
            session.close(true);
            throw failure;
        }
    }

    @Override
    @PreDestroy
    public void close() {
        client.stop();
    }

    public record RemoteFile(String name, long size, Instant modified) {}

    public static final class FileConflictException extends IOException {
        public FileConflictException(String message) {
            super(message);
        }
    }

    public enum UploadResult { UPLOADED, ALREADY_PRESENT }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    public static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches() && !name.endsWith(PART) && !name.endsWith(".tmp");
    }

    public static final class Session implements AutoCloseable {
        private final ClientSession session;
        private final SftpClient sftp;

        private Session(ClientSession session, SftpClient sftp) {
            this.session = session;
            this.sftp = sftp;
        }

        /** The key-exchange algorithm this connection negotiated. */
        public String negotiatedKex() {
            return session.getNegotiatedKexParameter(KexProposalOption.ALGORITHMS);
        }

        /** Complete-looking regular files only: {@code .part}/{@code .tmp}, hidden and oddly named files are skipped. */
        public List<RemoteFile> list(String dir) throws IOException {
            var files = new ArrayList<RemoteFile>();
            try {
                for (var entry : sftp.readDir(dir)) {
                    var attributes = entry.getAttributes();
                    if (attributes.isRegularFile() && validName(entry.getFilename())) {
                        files.add(new RemoteFile(entry.getFilename(), attributes.getSize(),
                                attributes.getModifyTime().toInstant()));
                    }
                }
            } catch (UncheckedIOException lazy) {
                // The directory iterator reports failures from inside hasNext()/next().
                if (lazy.getCause() instanceof SftpException missing && missing.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) {
                    return List.of();
                }
                throw lazy.getCause();
            } catch (SftpException missing) {
                if (missing.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) return List.of();
                throw missing;
            }
            files.sort(Comparator.comparing(RemoteFile::name));
            return files;
        }

        public byte[] read(String dir, String name, int maxBytes) throws IOException {
            requireName(name);
            try (InputStream in = sftp.read(dir + "/" + name)) {
                byte[] bytes = in.readNBytes(maxBytes + 1);
                if (bytes.length > maxBytes) throw new IOException("Remote file exceeds size limit");
                return bytes;
            }
        }

        public boolean exists(String dir, String name) throws IOException {
            requireName(name);
            return stat(dir + "/" + name) != null;
        }

        public UploadResult upload(String dir, String name, byte[] bytes) throws IOException {
            requireName(name);
            mkdirs(dir);
            String target = dir + "/" + name;
            if (stat(target) != null) return sameContent(target, bytes);
            String part = target + PART;
            // Truncate: a .part left behind by a crashed upload is overwritten, not appended to.
            try (OutputStream out = sftp.write(part, SftpClient.OpenMode.Write, SftpClient.OpenMode.Create,
                    SftpClient.OpenMode.Truncate)) {
                out.write(bytes);
            }
            var written = stat(part);
            if (written == null || written.getSize() != bytes.length) {
                throw new IOException("Upload was not completely written");
            }
            try {
                sftp.rename(part, target);
            } catch (SftpException raced) {
                // Another uploader may have finished first; the outcome is still decided by content.
                if (stat(target) == null) throw raced;
                sftp.remove(part);
                return sameContent(target, bytes);
            }
            return UploadResult.UPLOADED;
        }

        /**
         * Moves a file into {@code targetDir}; a name already taken there gets a timestamp suffix. A source that
         * is already gone (another poller moved it first) counts as done and returns {@code null}.
         */
        public String move(String dir, String name, String targetDir) throws IOException {
            requireName(name);
            mkdirs(targetDir);
            String targetName = name;
            if (stat(targetDir + "/" + targetName) != null) targetName = name + "." + System.currentTimeMillis();
            try {
                sftp.rename(dir + "/" + name, targetDir + "/" + targetName);
            } catch (SftpException failed) {
                if (failed.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE && stat(dir + "/" + name) == null) return null;
                throw failed;
            }
            return targetName;
        }

        public void delete(String dir, String name) throws IOException {
            requireName(name);
            sftp.remove(dir + "/" + name);
        }

        private UploadResult sameContent(String target, byte[] bytes) throws IOException {
            try (InputStream in = sftp.read(target)) {
                byte[] existing = in.readNBytes(bytes.length + 1);
                if (Arrays.equals(existing, bytes)) return UploadResult.ALREADY_PRESENT;
            }
            throw new FileConflictException("A different file already exists under that name");
        }

        private SftpClient.Attributes stat(String path) throws IOException {
            try {
                return sftp.stat(path);
            } catch (SftpException missing) {
                if (missing.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) return null;
                throw missing;
            }
        }

        private void mkdirs(String dir) throws IOException {
            String path = "";
            for (String segment : dir.split("/")) {
                path = path.isEmpty() ? segment : path + "/" + segment;
                if (stat(path) == null) {
                    try {
                        sftp.mkdir(path);
                    } catch (SftpException raced) {
                        if (stat(path) == null) throw raced;
                    }
                }
            }
        }

        private static void requireName(String name) {
            if (!validName(name)) throw new IllegalArgumentException("Invalid remote file name");
        }

        @Override
        public void close() {
            try {
                sftp.close();
            } catch (IOException ignored) {
                // closing the session below ends the connection either way
            } finally {
                session.close(true);
            }
        }
    }
}
