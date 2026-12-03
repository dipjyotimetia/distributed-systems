package com.banking.transactionsservice.client;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * With the {@code mtls} profile active, the gRPC channel to the accounts ledger is bound to an SSL
 * bundle that loads the client certificate, key and CA. accounts-service requires them when its own
 * {@code mtls} profile is on (Compose default); the HMAC movement signature is unchanged.
 */
@SpringBootTest
@ActiveProfiles({"test", "mtls"})
class LedgerMtlsProfileTest {

    @MockitoBean
    private FraudServiceClient fraudServiceClient;

    @MockitoBean
    private KafkaTemplate<String, byte[]> kafkaTemplate;

    @Autowired
    private Environment environment;

    @Autowired
    private SslBundles sslBundles;

    @DynamicPropertySource
    static void certificates(DynamicPropertyRegistry registry) {
        registry.add("MTLS_CERT", () -> path("mtls/test-client.crt"));
        registry.add("MTLS_KEY", () -> path("mtls/test-client.key"));
        registry.add("MTLS_CA", () -> path("mtls/test-ca.crt"));
    }

    private static String path(String resource) {
        try {
            return new ClassPathResource(resource).getFile().getAbsolutePath();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void ledgerChannelUsesTheMutualTlsBundle() {
        assertEquals("true", environment.getProperty("spring.grpc.client.channel.accounts-ledger.ssl.enabled"));
        assertEquals("ledger-mtls", environment.getProperty("spring.grpc.client.channel.accounts-ledger.ssl.bundle"));
        SslBundle bundle = sslBundles.getBundle("ledger-mtls");
        assertNotNull(bundle.getManagers().getKeyManagerFactory(), "client certificate and key are loaded");
        assertNotNull(bundle.getManagers().getTrustManagerFactory(), "CA is loaded");
    }
}
