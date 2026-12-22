package com.banking.accountsservice.grpc;

import com.banking.accountsservice.security.JwtTokenUtil;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import com.banking.accountsservice.service.MovementReservations.Action;
import com.banking.accountsservice.service.MovementReservations.Movement;
import com.banking.accountsservice.service.MovementReservations.Narrative;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.MetadataUtils;
import ledger.v1.AccountLedgerGrpc;
import ledger.v1.ExactMovementCommand;
import ledger.v1.MovementRequest;
import ledger.v1.MovementScope;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.banking.accountsservice.grpc.MtlsTestSupport.path;
import static com.banking.accountsservice.grpc.MtlsTestSupport.tlsChannel;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * mTLS identity → allowed movement shapes. The throw-away test PKI has no cards-service certificate, so the
 * {@code intruder-service} certificate stands in for a debit-only caller and {@code transactions-service}
 * for an unrestricted one. Requests are correctly HMAC-signed: the only difference is the caller identity.
 */
class LedgerDebitOnlyClientsTest {
    private static final String SECRET = "debit-only-test-movement-secret-32-bytes";
    private static final MovementReservations reservations = mock(MovementReservations.class);
    private static Server server;

    @BeforeAll
    static void start() throws Exception {
        LedgerGrpcService service = new LedgerGrpcService(reservations, mock(AccountService.class),
                mock(JwtTokenUtil.class), SECRET);
        ReflectionTestUtils.setField(service, "exactInternalSecret", SECRET);
        ReflectionTestUtils.setField(service, "exactOutboundSecret", SECRET);
        service.setDebitOnlyClients("intruder-service");
        server = NettyServerBuilder.forPort(0)
                .sslContext(LedgerMtls.serverContext(path("server.crt"), path("server.key"), path("test-ca.crt")))
                .addService(service)
                .intercept(new LedgerGrpcServer.HeaderInterceptor())
                .intercept(LedgerMtls.allowlist(LedgerMtls.allowedClients("transactions-service,intruder-service")))
                .build().start();
    }

    @AfterAll
    static void stop() {
        server.shutdownNow();
    }

    @BeforeEach
    void reset() {
        clearInvocations(reservations);
    }

    private static String sign(String data) throws Exception {
        return HexFormat.of().formatHex(LedgerGrpcService.mac(SECRET, data));
    }

    private static Status.Code apply(String client, Long from, Long to) throws Exception {
        UUID operation = UUID.randomUUID();
        MovementRequest.Builder request = MovementRequest.newBuilder()
                .setOperationId(operation.toString()).setAction("RESERVE").setUserId(42).setAmount("25.00");
        if (from != null) request.setFromAccountId(from);
        if (to != null) request.setToAccountId(to);
        String signature = sign(LedgerGrpcService.canonical("account-movement:v1:", operation, Action.RESERVE,
                new Movement(42, from, to, new BigDecimal("25.00")), null, Narrative.NONE));
        return call(client, signature, stub -> stub.applyMovement(request.build()));
    }

    private static Status.Code exact(String client, Long from, Long to) throws Exception {
        UUID operation = UUID.randomUUID();
        ExactMovementCommand.Builder command = ExactMovementCommand.newBuilder()
                .setOperationId(operation.toString()).setUserId(42).setAmount("25.00").setCurrency("AUD")
                .setScope(MovementScope.MOVEMENT_SCOPE_INTERNAL);
        if (from != null) command.setFromAccountId(from);
        if (to != null) command.setToAccountId(to);
        String signature = sign(LedgerGrpcService.canonical("exact-internal-movement:v1:AUD:", operation,
                Action.RESERVE, new Movement(42, from, to, new BigDecimal("25.00")), null, Narrative.NONE));
        return call(client, signature, stub -> stub.reserve(command.build()));
    }

    private interface Rpc {
        void run(AccountLedgerGrpc.AccountLedgerBlockingStub stub);
    }

    private static Status.Code call(String client, String signature, Rpc rpc) throws Exception {
        ManagedChannel channel = tlsChannel(server.getPort(), client);
        try {
            Metadata headers = new Metadata();
            headers.put(LedgerGrpcService.SIGNATURE, signature);
            rpc.run(AccountLedgerGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers)));
            return Status.Code.OK;
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode();
        } finally {
            channel.shutdownNow();
        }
    }

    @Test
    void debitOnlyClientMayDebit() throws Exception {
        assertEquals(Status.Code.OK, apply("intruder-client", 1001L, null));
        verify(reservations).apply(any(), any(), any(), any(Narrative.class));
    }

    @Test
    void debitOnlyClientMayNotCredit() throws Exception {
        assertEquals(Status.Code.PERMISSION_DENIED, apply("intruder-client", null, 1002L));
        verify(reservations, never()).apply(any(), any(), any(), any(Narrative.class));
    }

    @Test
    void debitOnlyClientMayNotTransfer() throws Exception {
        assertEquals(Status.Code.PERMISSION_DENIED, apply("intruder-client", 1001L, 1002L));
        verify(reservations, never()).apply(any(), any(), any(), any(Narrative.class));
    }

    @Test
    void debitOnlyClientMayNotCreditThroughExactMovements() throws Exception {
        assertEquals(Status.Code.PERMISSION_DENIED, exact("intruder-client", null, 1002L));
        verify(reservations, never()).applyExact(any(), any(), any(), anyString(), anyBoolean());
    }

    @Test
    void unrestrictedClientKeepsFullAccess() throws Exception {
        assertEquals(Status.Code.OK, apply("transactions-client", null, 1002L));
        assertEquals(Status.Code.OK, apply("transactions-client", 1001L, 1002L));
        assertEquals(Status.Code.OK, exact("transactions-client", 1001L, 1002L));
    }

    @Test
    void debitOnlyDecision() {
        Set<String> cards = LedgerMtls.clientSet(" cards-service , ");
        assertEquals(Set.of("cards-service"), cards);
        assertTrue(LedgerMtls.debitOnly(List.of("cards-service", "banking-cards", "localhost"), cards));
        // A certificate carrying an unrestricted name as well is still limited.
        assertTrue(LedgerMtls.debitOnly(List.of("transactions-service", "cards-service"), cards));
        assertFalse(LedgerMtls.debitOnly(List.of("transactions-service", "localhost"), cards));
        assertFalse(LedgerMtls.debitOnly(List.of("payments-worker"), cards));
        // mTLS disabled: no identity in the context, current behaviour (no restriction).
        assertFalse(LedgerMtls.debitOnly(null, cards));
        assertFalse(LedgerMtls.debitOnly(List.of("cards-service"), LedgerMtls.clientSet("")));
    }
}
