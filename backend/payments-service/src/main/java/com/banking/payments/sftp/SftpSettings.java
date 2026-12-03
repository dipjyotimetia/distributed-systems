package com.banking.payments.sftp;

import java.time.Duration;
import java.util.Objects;

/**
 * Connection and layout settings. Directories are relative to the SFTP user's home; with a chrooted server
 * (atmoz/sftp) that is the chroot itself.
 *
 * <p>Layout: the bank drops statements into {@code inboxDir}; this service uploads to {@code outboxDir};
 * both sides write {@code <file>.ack} into {@code ackDir}; processed files move to
 * {@code archiveDir/yyyy-MM-dd/} and rejected ones to {@code errorDir}.
 *
 * @param hostKeySha256 expected "SHA256:..." server key fingerprint; blank only when verification is off
 * @param verifyHostKey false accepts any server key (development only)
 * @param minFileAge   files modified more recently than this are left alone (the sender may still be writing)
 * @param incompleteGrace a file that is still not a complete document after this long is quarantined
 * @param kexAlgorithms comma-separated SSH key-exchange names in preference order; blank means the default
 *                      (hybrid post-quantum first, classical fallback), see {@link SftpKex}
 */
public record SftpSettings(String host, int port, String username, String password, String hostKeySha256,
                           boolean verifyHostKey, Duration timeout, Duration minFileAge, Duration incompleteGrace,
                           String inboxDir, String outboxDir, String ackDir, String archiveDir, String errorDir,
                           String kexAlgorithms) {
    public SftpSettings(String host, int port, String username, String password, String hostKeySha256,
                        boolean verifyHostKey, Duration timeout, Duration minFileAge, Duration incompleteGrace,
                        String inboxDir, String outboxDir, String ackDir, String archiveDir, String errorDir) {
        this(host, port, username, password, hostKeySha256, verifyHostKey, timeout, minFileAge, incompleteGrace,
                inboxDir, outboxDir, ackDir, archiveDir, errorDir, "");
    }

    public SftpSettings {
        SftpKex.names(kexAlgorithms); // fail at startup on an unknown algorithm
        Objects.requireNonNull(host, "host");
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(password, "password");
        if (host.isBlank() || username.isBlank() || password.isBlank()) {
            throw new IllegalArgumentException("SFTP host, username and password are required");
        }
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid SFTP port");
        if (verifyHostKey && (hostKeySha256 == null || !hostKeySha256.startsWith("SHA256:"))) {
            throw new IllegalArgumentException("SFTP_HOST_KEY_SHA256 (SHA256:...) is required unless SFTP_VERIFY_HOST_KEY=false");
        }
        for (String dir : new String[] {inboxDir, outboxDir, ackDir, archiveDir, errorDir}) {
            if (dir == null || !dir.matches("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*") || dir.contains("..")) {
                throw new IllegalArgumentException("Invalid SFTP directory");
            }
        }
    }

    @Override
    public String toString() {
        return "SftpSettings[" + username + "@" + host + ":" + port + "]";
    }
}
