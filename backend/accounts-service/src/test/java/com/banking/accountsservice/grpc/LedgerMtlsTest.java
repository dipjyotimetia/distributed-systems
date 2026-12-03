package com.banking.accountsservice.grpc;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import ledger.v1.AccountLedgerGrpc;
import ledger.v1.GetAccountRequest;
import ledger.v1.GetAccountResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.banking.accountsservice.grpc.MtlsTestSupport.path;
import static com.banking.accountsservice.grpc.MtlsTestSupport.tlsChannel;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Real TLS handshakes against the ledger server's mTLS setup (LedgerMtls). */
class LedgerMtlsTest {
    private static Server server;

    @BeforeAll
    static void start() throws Exception {
        server = NettyServerBuilder.forPort(0)
                .sslContext(LedgerMtls.serverContext(path("server.crt"), path("server.key"), path("test-ca.crt")))
                .intercept(LedgerMtls.allowlist(LedgerMtls.allowedClients("transactions-service, cards-service")))
                .addService(new AccountLedgerGrpc.AccountLedgerImplBase() {
                    @Override
                    public void getAccount(GetAccountRequest request, StreamObserver<GetAccountResponse> response) {
                        response.onNext(GetAccountResponse.newBuilder().setAccountId(request.getAccountId()).build());
                        response.onCompleted();
                    }
                }).build().start();
    }

    @AfterAll
    static void stop() {
        server.shutdownNow();
    }

    private static Status.Code call(ManagedChannel channel) {
        try {
            AccountLedgerGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                    .getAccount(GetAccountRequest.newBuilder().setAccountId(7).build());
            return Status.Code.OK;
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode();
        } finally {
            channel.shutdownNow();
        }
    }

    @Test
    void allowlistedClientCertificateIsServed() throws Exception {
        assertEquals(Status.Code.OK, call(tlsChannel(server.getPort(), "transactions-client")));
    }

    @Test
    void validCertificateOutsideTheAllowlistIsDenied() throws Exception {
        assertEquals(Status.Code.PERMISSION_DENIED, call(tlsChannel(server.getPort(), "intruder-client")));
    }

    @Test
    void certificateFromAnUntrustedCaIsRejectedAtTheHandshake() throws Exception {
        assertEquals(Status.Code.UNAVAILABLE, call(tlsChannel(server.getPort(), "rogue-client")));
    }

    @Test
    void clientWithoutACertificateIsRejectedAtTheHandshake() throws Exception {
        assertEquals(Status.Code.UNAVAILABLE, call(tlsChannel(server.getPort(), null)));
    }

    @Test
    void plaintextClientIsRejected() {
        assertEquals(Status.Code.UNAVAILABLE,
                call(ManagedChannelBuilder.forAddress("localhost", server.getPort()).usePlaintext().build()));
    }

    @Test
    void tls12OnlyClientIsRejected() throws Exception {
        assertEquals(Status.Code.UNAVAILABLE, call(tlsChannel(server.getPort(), "transactions-client", "TLSv1.2")));
    }

    @Test
    void emptyAllowlistFailsClosed() {
        assertThrows(IllegalStateException.class, () -> LedgerMtls.allowedClients(" , "));
        assertEquals(Set.of("a", "b"), LedgerMtls.allowedClients("a, b"));
    }
}
