package com.banking.transactionsservice.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FraudServiceClientTest {

    @Test
    void failOpenApprovesWhenFraudIsDown() {
        var response = new FraudServiceClient(null, true).unavailable("1", "2", new IllegalStateException("down"));
        assertTrue(response.getApproved());
        assertTrue(response.getReason().contains("fail-open"));
    }

    @Test
    void failClosedRejectsWhenFraudIsDown() {
        var response = new FraudServiceClient(null, false).unavailable("1", "2", new IllegalStateException("down"));
        assertFalse(response.getApproved());
        assertTrue(response.getReason().contains("fail-closed"));
    }

    @Test
    void tlsHandshakeFailureFailsClosedEvenWhenFailOpenIsConfigured() {
        var cause = new javax.net.ssl.SSLHandshakeException("PKIX path building failed");
        var failure = new RuntimeException("UNAVAILABLE: ssl exception", cause);
        var response = new FraudServiceClient(null, true).unavailable("1", "2", failure);
        assertFalse(response.getApproved());
        assertTrue(response.getReason().contains("fail-closed"));
    }

    @Test
    void handshakeFailureIsRecognisedFromTheMessageToo() {
        assertTrue(FraudServiceClient.isTlsFailure(new RuntimeException("UNAVAILABLE", new RuntimeException("TLS alert: bad certificate"))));
        assertFalse(FraudServiceClient.isTlsFailure(new RuntimeException("UNAVAILABLE: connection refused")));
    }
}
