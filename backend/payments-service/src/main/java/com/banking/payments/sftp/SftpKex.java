package com.banking.payments.sftp;

import org.apache.sshd.client.ClientBuilder;
import org.apache.sshd.common.kex.BuiltinDHFactories;
import org.apache.sshd.common.kex.KeyExchangeFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * SSH key-exchange selection. Hybrid post-quantum algorithms (ML-KEM-768 + X25519, then sntrup761 + X25519) are
 * offered first so a PQ-capable bank server negotiates them; the classical algorithms stay behind them so
 * counterparties without PQ support keep working. {@code SFTP_KEX_ALGORITHMS} (comma-separated, in preference
 * order) replaces the default list and is validated at startup.
 */
final class SftpKex {
    /** Preference order: hybrid PQ first, then the classical fallbacks. */
    static final List<String> DEFAULT = List.of(
            "mlkem768x25519-sha256",
            "sntrup761x25519-sha512",
            "sntrup761x25519-sha512@openssh.com",
            "curve25519-sha256",
            "curve25519-sha256@libssh.org",
            "ecdh-sha2-nistp256",
            "ecdh-sha2-nistp384",
            "ecdh-sha2-nistp521",
            "diffie-hellman-group-exchange-sha256",
            "diffie-hellman-group16-sha512",
            "diffie-hellman-group18-sha512",
            "diffie-hellman-group14-sha256");

    private SftpKex() {}

    /** Algorithms that count as post-quantum hybrids. */
    static boolean isPostQuantum(String name) {
        return name != null && (name.startsWith("mlkem") || name.startsWith("sntrup"));
    }

    /**
     * The ordered algorithm names for a setting value; blank means {@link #DEFAULT}. An unknown or (on this
     * runtime) unsupported name is a configuration error and throws.
     */
    static List<String> names(String configured) {
        if (configured == null || configured.isBlank()) return DEFAULT;
        var names = new LinkedHashSet<String>();
        for (String raw : configured.split(",")) {
            String name = raw.trim();
            if (name.isEmpty()) continue;
            BuiltinDHFactories factory = BuiltinDHFactories.fromFactoryName(name);
            if (factory == null) {
                throw new IllegalArgumentException("Unknown SFTP_KEX_ALGORITHMS entry '" + name + "'; supported: "
                        + supportedNames());
            }
            if (!factory.isSupported()) {
                throw new IllegalArgumentException("SFTP_KEX_ALGORITHMS entry '" + name
                        + "' is not supported by this JVM; supported: " + supportedNames());
            }
            names.add(factory.getName());
        }
        if (names.isEmpty()) throw new IllegalArgumentException("SFTP_KEX_ALGORITHMS lists no algorithms");
        return List.copyOf(names);
    }

    /** Factories for the client, in preference order. Default entries this JVM cannot run are skipped. */
    static List<KeyExchangeFactory> factories(String configured) {
        boolean explicit = configured != null && !configured.isBlank();
        var factories = new ArrayList<KeyExchangeFactory>();
        for (String name : names(configured)) {
            BuiltinDHFactories factory = BuiltinDHFactories.fromFactoryName(name);
            if (factory != null && (explicit || factory.isSupported())) {
                factories.add(ClientBuilder.DH2KEX.apply(factory));
            }
        }
        return factories;
    }

    private static List<String> supportedNames() {
        return BuiltinDHFactories.VALUES.stream().filter(BuiltinDHFactories::isSupported)
                .map(BuiltinDHFactories::getName).toList();
    }
}
