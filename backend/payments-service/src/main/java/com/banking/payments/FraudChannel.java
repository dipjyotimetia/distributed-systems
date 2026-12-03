package com.banking.payments;

import io.grpc.ChannelCredentials;
import io.grpc.ClientInterceptor;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.TlsChannelCredentials;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/**
 * Builds the gRPC channel to fraud-service. fraud-service requires mutual TLS by default, so when
 * {@code MTLS_ENABLED=true} the channel presents {@code MTLS_CERT}/{@code MTLS_KEY} and trusts only
 * {@code MTLS_CA}; otherwise it stays plaintext (explicit opt-out, tests).
 */
final class FraudChannel {
    private FraudChannel() {
    }

    static ManagedChannel build(String target, ClientInterceptor... interceptors) {
        return Grpc.newChannelBuilder(target, credentials(System.getenv())).intercept(interceptors).build();
    }

    static ChannelCredentials credentials(Map<String, String> env) {
        if (!"true".equals(env.get("MTLS_ENABLED"))) {
            return InsecureChannelCredentials.create();
        }
        try {
            return TlsChannelCredentials.newBuilder()
                    .keyManager(file(env, "MTLS_CERT"), file(env, "MTLS_KEY"))
                    .trustManager(file(env, "MTLS_CA"))
                    .build();
        } catch (IOException e) {
            throw new UncheckedIOException("MTLS_ENABLED=true but the certificate files could not be loaded", e);
        }
    }

    private static File file(Map<String, String> env, String name) {
        String path = env.get(name);
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("MTLS_ENABLED=true requires " + name);
        }
        return new File(path);
    }
}
