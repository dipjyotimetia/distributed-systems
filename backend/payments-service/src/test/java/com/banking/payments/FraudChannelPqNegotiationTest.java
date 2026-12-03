package com.banking.payments;

import io.grpc.ChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jsse.BCSSLParameters;
import org.bouncycastle.jsse.BCSSLSocket;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Records which key exchange the payments-worker fraud channel negotiates, using the production
 * {@link FraudChannel#credentials} (grpc-netty-shaded). The peer is a Bouncy Castle TLS 1.3 server (test scope only)
 * restricted to ONE named group, so a completed mutual-TLS handshake can only have used that group.
 */
class FraudChannelPqNegotiationTest {
    private static final Provider BC = new BouncyCastleJsseProvider(new BouncyCastleProvider());
    private static final String HYBRID = "X25519MLKEM768";

    @Test
    void channelNegotiatesTheHybridGroupWithAHybridOnlyServer() throws Exception {
        SSLSession session = handshakeAgainst(HYBRID).get(15, TimeUnit.SECONDS);
        assertEquals("TLSv1.3", session.getProtocol());
    }

    @Test
    void channelStillReachesAClassicalOnlyServer() throws Exception {
        SSLSession session = handshakeAgainst("x25519").get(15, TimeUnit.SECONDS);
        assertEquals("TLSv1.3", session.getProtocol());
    }

    private static CompletableFuture<SSLSession> handshakeAgainst(String serverGroup) throws Exception {
        HybridServer server = new HybridServer(serverGroup);
        ChannelCredentials credentials = FraudChannel.credentials(Map.of(
                "MTLS_ENABLED", "true",
                "MTLS_CERT", path("mtls/test-client.crt"),
                "MTLS_KEY", path("mtls/test-client.key"),
                "MTLS_CA", path("mtls/test-ca.crt")));
        ManagedChannel channel = NettyChannelBuilder.forTarget("localhost:" + server.port(), credentials)
                .overrideAuthority("transactions-service").build();
        channel.getState(true);
        return server.handshake.whenComplete((session, error) -> {
            channel.shutdownNow();
            server.close();
        });
    }

    /** BCJSSE TLS 1.3 server that requires a client certificate and enables exactly one named group. */
    private static final class HybridServer {
        final CompletableFuture<SSLSession> handshake = new CompletableFuture<>();
        private final SSLServerSocket socket;

        HybridServer(String namedGroup) throws Exception {
            SSLContext context = SSLContext.getInstance("TLSv1.3", BC);
            context.init(keyManagers(BC).getKeyManagers(), trustManagers(BC).getTrustManagers(), new SecureRandom());
            socket = (SSLServerSocket) context.getServerSocketFactory().createServerSocket(0);
            Thread.ofPlatform().daemon().start(() -> {
                try (SSLSocket client = (SSLSocket) socket.accept()) {
                    BCSSLParameters parameters = new BCSSLParameters();
                    parameters.setProtocols(new String[]{"TLSv1.3"});
                    parameters.setNamedGroups(new String[]{namedGroup});
                    parameters.setNeedClientAuth(true);
                    parameters.setApplicationProtocols(new String[]{"h2"});
                    ((BCSSLSocket) client).setParameters(parameters);
                    client.startHandshake();
                    handshake.complete(client.getSession());
                } catch (Exception e) {
                    handshake.completeExceptionally(e);
                }
            });
        }

        int port() {
            return socket.getLocalPort();
        }

        void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // test teardown
            }
        }
    }

    private static KeyManagerFactory keyManagers(Provider provider) throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        X509Certificate certificate = (X509Certificate) factory.generateCertificate(open("mtls/test-client.crt"));
        String pem = new String(open("mtls/test-client.key").readAllBytes())
                .replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        PrivateKey key = KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("client", key, new char[0], new java.security.cert.Certificate[]{certificate});
        KeyManagerFactory keys = provider == null
                ? KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                : KeyManagerFactory.getInstance("PKIX", provider);
        keys.init(store, new char[0]);
        return keys;
    }

    private static TrustManagerFactory trustManagers(Provider provider) throws Exception {
        X509Certificate ca = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(open("mtls/test-ca.crt"));
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("ca", ca);
        TrustManagerFactory trust = provider == null
                ? TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                : TrustManagerFactory.getInstance("PKIX", provider);
        trust.init(store);
        return trust;
    }

    private static String path(String resource) throws IOException {
        return new ClassPathResource(resource).getFile().getAbsolutePath();
    }

    private static InputStream open(String resource) throws IOException {
        return new ClassPathResource(resource).getInputStream();
    }
}
