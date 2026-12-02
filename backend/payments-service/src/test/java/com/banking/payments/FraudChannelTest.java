package com.banking.payments;

import io.grpc.InsecureChannelCredentials;
import org.junit.jupiter.api.Test;

import java.io.UncheckedIOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FraudChannelTest {

    @Test
    void staysPlaintextUnlessMutualTlsIsEnabled() {
        assertInstanceOf(InsecureChannelCredentials.class, FraudChannel.credentials(Map.of()));
        assertInstanceOf(InsecureChannelCredentials.class, FraudChannel.credentials(Map.of("MTLS_ENABLED", "false")));
    }

    @Test
    void enabledWithoutCertificatePathsFailsClosed() {
        assertThrows(IllegalStateException.class, () -> FraudChannel.credentials(Map.of("MTLS_ENABLED", "true")));
    }

    @Test
    void enabledWithUnreadableCertificatesFailsClosed() {
        Map<String, String> env = Map.of("MTLS_ENABLED", "true", "MTLS_CERT", "/nonexistent/c.crt",
                "MTLS_KEY", "/nonexistent/c.key", "MTLS_CA", "/nonexistent/ca.crt");
        assertThrows(UncheckedIOException.class, () -> FraudChannel.credentials(env));
    }
}
