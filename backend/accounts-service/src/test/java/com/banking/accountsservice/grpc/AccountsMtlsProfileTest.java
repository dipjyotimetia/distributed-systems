package com.banking.accountsservice.grpc;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import ledger.v1.AccountLedgerGrpc;
import ledger.v1.GetAccountRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.concurrent.TimeUnit;

import static com.banking.accountsservice.grpc.MtlsTestSupport.path;
import static com.banking.accountsservice.grpc.MtlsTestSupport.tlsChannel;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Guards the default Compose wiring: with the {@code mtls} profile the ledger gRPC server binds
 * server TLS with a required client certificate and the {@code MTLS_ALLOWED_CLIENTS} allowlist.
 */
@SpringBootTest
@ActiveProfiles({"test", "mtls"})
class AccountsMtlsProfileTest {
    @Autowired
    private LedgerGrpcServer ledger;

    @Autowired
    private Environment environment;

    @DynamicPropertySource
    static void certificates(DynamicPropertyRegistry registry) {
        registry.add("MTLS_CERT", () -> path("server.crt"));
        registry.add("MTLS_KEY", () -> path("server.key"));
        registry.add("MTLS_CA", () -> path("test-ca.crt"));
        registry.add("MTLS_ALLOWED_CLIENTS", () -> "transactions-service,cards-service");
    }

    private Status.Code getAccount(ManagedChannel channel) {
        try {
            // No Authorization header: a call that reaches the service answers UNAUTHENTICATED.
            AccountLedgerGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                    .getAccount(GetAccountRequest.newBuilder().setAccountId(1).build());
            return Status.Code.OK;
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode();
        } finally {
            channel.shutdownNow();
        }
    }

    @Test
    void profileEnablesServerTlsWithTheAllowlist() {
        assertEquals("true", environment.getProperty("ledger.grpc.tls.enabled"));
        assertEquals("transactions-service,cards-service", environment.getProperty("ledger.grpc.tls.allowed-clients"));
    }

    @Test
    void allowlistedCallerReachesTheLedger() throws Exception {
        assertEquals(Status.Code.UNAUTHENTICATED, getAccount(tlsChannel(ledger.port(), "transactions-client")));
    }

    @Test
    void otherIdentitiesAndPlaintextAreRefused() throws Exception {
        assertEquals(Status.Code.PERMISSION_DENIED, getAccount(tlsChannel(ledger.port(), "intruder-client")));
        assertEquals(Status.Code.UNAVAILABLE,
                getAccount(ManagedChannelBuilder.forAddress("localhost", ledger.port()).usePlaintext().build()));
    }
}
