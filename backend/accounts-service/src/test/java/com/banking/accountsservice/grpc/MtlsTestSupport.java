package com.banking.accountsservice.grpc;

import io.grpc.ManagedChannel;
import io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.NettyChannelBuilder;
import io.netty.handler.ssl.SslContextBuilder;
import org.springframework.core.io.ClassPathResource;

import java.io.File;
import java.io.IOException;

/** Client-side helpers over the throw-away PKI in {@code src/test/resources/mtls}. */
final class MtlsTestSupport {
    private MtlsTestSupport() {
    }

    static String path(String name) {
        try {
            return new ClassPathResource("mtls/" + name).getFile().getAbsolutePath();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A TLS channel presenting {@code client} (or no certificate when null), speaking only {@code protocols}. */
    static ManagedChannel tlsChannel(int port, String client, String... protocols) throws IOException {
        SslContextBuilder ssl = GrpcSslContexts.forClient().trustManager(new File(path("test-ca.crt")));
        if (client != null) {
            ssl.keyManager(new File(path(client + ".crt")), new File(path(client + ".key")));
        }
        if (protocols.length > 0) {
            ssl.protocols(protocols);
        }
        return NettyChannelBuilder.forAddress("localhost", port).overrideAuthority("accounts-service")
                .sslContext(ssl.build()).build();
    }
}
