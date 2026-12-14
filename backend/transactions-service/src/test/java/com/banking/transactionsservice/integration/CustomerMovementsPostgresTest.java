package com.banking.transactionsservice.integration;

import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.contract.model.MovementIntent;
import com.banking.transactionsservice.contract.model.MovementMoney;
import com.banking.transactionsservice.contract.model.MovementOutcome;
import com.banking.transactionsservice.service.CustomerMovements;
import com.banking.transactionsservice.service.MovementCoordinator.Action;
import fraud.v1.Fraud.FraudCheckResponse;
import io.grpc.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "MICROSVC_TX_POSTGRES_URL", matches = ".+")
class CustomerMovementsPostgresTest {
    private static final long USER = 71231L;

    @Autowired private CustomerMovements movements;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AccountsServiceClient accounts;
    @MockitoBean private FraudServiceClient fraud;
    @Autowired private tools.jackson.databind.ObjectMapper json;

    @Test
    void exactAmountMustBeAJsonString() {
        assertThrows(tools.jackson.core.JacksonException.class, () -> json.readValue("""
                {"type":"DEPOSIT","toAccountId":91,"money":{"currency":"AUD","amount":25.50}}
                """, MovementIntent.class));
        assertEquals("25.50", json.readValue("""
                {"type":"DEPOSIT","toAccountId":91,"money":{"currency":"AUD","amount":"25.50"}}
                """, MovementIntent.class).getMoney().getAmount());
    }

    @Test
    void concurrentRetryAndLostAccountAcknowledgementRecoverTheSamePosting() {
        String key = UUID.randomUUID().toString();
        var attempts = IntStream.range(0, 8)
                .mapToObj(index -> CompletableFuture.supplyAsync(() -> movements.submit(USER, key, deposit("25.50"))))
                .toList();
        UUID id = attempts.getFirst().join().getId();
        for (var attempt : attempts) assertEquals(id, attempt.join().getId());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> movements.submit(USER, key, deposit("25.51"))).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> movements.get(USER + 1, id)).getStatusCode().value());
        verifyNoInteractions(accounts, fraud);

        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(decision(false, "external-verification-unavailable"));
        movements.recover();
        assertEquals("SCREENING_UNAVAILABLE", movements.get(USER, id).getReasonCode());
        assertEquals(id, movements.submit(USER, key, deposit("25.5")).getId());
        // A movement is screened under the same ISO 18245 code as a legacy deposit, never a free-text category.
        verify(fraud, times(1)).checkTransaction(anyString(), anyString(), anyDouble(), eq("DEPOSIT"), eq("6011"));
        verifyNoInteractions(accounts);

        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(decision(true, "approved"));
        doThrow(Status.UNAVAILABLE.asRuntimeException()).doNothing()
                .when(accounts).applyExact(eq(id), eq(Action.COMMIT), any(), eq("AUD"));
        retry(id);
        movements.recover();
        assertEquals(MovementOutcome.StatusEnum.PENDING, movements.get(USER, id).getStatus());
        assertEquals(0, pendingEvents(id));

        retry(id);
        movements.recover();
        var posted = movements.submit(USER, key, deposit("25.50"));
        assertEquals(id, posted.getId());
        assertEquals(MovementOutcome.StatusEnum.POSTED, posted.getStatus());
        assertEquals(1, pendingEvents(id));
        verify(accounts, times(1)).applyExact(eq(id), eq(Action.RESERVE), any(), eq("AUD"));
        verify(accounts, times(2)).applyExact(eq(id), eq(Action.COMMIT), any(), eq("AUD"));
        assertEquals(1, legacyRows(id));
        assertEquals("AUD", jdbc.queryForObject("""
                SELECT source_currency FROM transactions_service.transactions WHERE movement_id = ?
                """, String.class, id));

        jdbc.update("""
                UPDATE transactions_service.customer_movements
                SET stage = 'POST', next_attempt = clock_timestamp() WHERE id = ?
                """, id);
        movements.recover();
        assertEquals(MovementOutcome.StatusEnum.POSTED, movements.get(USER, id).getStatus());
        assertEquals(1, legacyRows(id));
        assertEquals(1, pendingEvents(id));
        assertEquals(0, jdbc.queryForObject("""
                SELECT count(*) FROM transactions_service.transactions
                WHERE movement_id = ? AND amount <> 25.50
                """, Integer.class, id));
        verify(accounts, times(3)).applyExact(eq(id), eq(Action.COMMIT), any(), eq("AUD"));
    }

    @Test
    void aRetriedReserveDoesNotReEvaluateLimitsForAnExistingHold() {
        long user = USER + 100;
        UUID id = movements.submit(user, UUID.randomUUID().toString(), withdrawal("40.00")).getId();
        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(decision(true, "approved"));
        doThrow(Status.UNAVAILABLE.asRuntimeException()).doNothing()
                .when(accounts).applyExact(eq(id), eq(Action.RESERVE), any(), eq("AUD"));
        movements.recover(); // screening, durable charge, then the first reservation attempt fails
        assertEquals("LEDGER_UNRESOLVED", movements.get(user, id).getReasonCode());
        assertEquals(1, charges(id));

        // Tighten the limit below what is already charged: a fresh evaluation would now reject.
        jdbc.update("INSERT INTO transactions_service.customer_limit_overrides (user_id, daily_limit) VALUES (?, 1.00)", user);
        retry(id);
        movements.recover();
        assertEquals(MovementOutcome.StatusEnum.POSTED, movements.get(user, id).getStatus());
        verify(accounts, times(2)).applyExact(eq(id), eq(Action.RESERVE), any(), eq("AUD"));
        verify(accounts, never()).applyExact(eq(id), eq(Action.COMPENSATE), any(), eq("AUD"));
        assertEquals(1, charges(id));
    }

    @Test
    void aDefiniteLedgerRefusalGivesTheLimitChargeBack() {
        long user = USER + 101;
        UUID id = movements.submit(user, UUID.randomUUID().toString(), withdrawal("40.00")).getId();
        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(decision(true, "approved"));
        doThrow(Status.FAILED_PRECONDITION.asRuntimeException())
                .when(accounts).applyExact(eq(id), eq(Action.RESERVE), any(), eq("AUD"));
        movements.recover();
        assertEquals(MovementOutcome.StatusEnum.REJECTED, movements.get(user, id).getStatus());
        assertEquals(0, charges(id));
    }

    @Test
    void anOverLimitMovementIsRefusedAtSubmissionAndNothingIsStored() {
        long user = USER + 102;
        jdbc.update("INSERT INTO transactions_service.customer_limit_overrides (user_id, per_transaction_max) VALUES (?, 10.00)", user);
        var failure = assertThrows(ResponseStatusException.class,
                () -> movements.submit(user, UUID.randomUUID().toString(), withdrawal("40.00")));
        assertEquals(422, failure.getStatusCode().value());
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM transactions_service.customer_movements WHERE user_id = ?", Integer.class, user));
    }

    @Test
    void aPermissionDeniedReserveIsRejectedAndReleasesTheLimit() {
        long user = USER + 103;
        UUID id = movements.submit(user, UUID.randomUUID().toString(), withdrawal("40.00")).getId();
        approveFraud();
        doThrow(Status.PERMISSION_DENIED.asRuntimeException())
                .when(accounts).applyExact(eq(id), eq(Action.RESERVE), any(), eq("AUD"));
        movements.recover();
        var outcome = movements.get(user, id);
        assertEquals(MovementOutcome.StatusEnum.REJECTED, outcome.getStatus());
        assertEquals("LEDGER_REFUSED", outcome.getReasonCode());
        assertEquals(0, charges(id));
        assertEquals(1, lifecycleEvents(id, "REJECTED"));
    }

    @Test
    void anUnresolvedPostStopsRetryingAndAnOperatorCanCompensate() {
        long user = USER + 104;
        UUID id = movements.submit(user, UUID.randomUUID().toString(), withdrawal("40.00")).getId();
        approveFraud();
        doThrow(Status.UNAVAILABLE.asRuntimeException())
                .when(accounts).applyExact(eq(id), eq(Action.COMMIT), any(), eq("AUD"));
        movements.recover(); // screening, charge, reserve, then the first commit attempt fails
        assertEquals(1, attempts(id));
        // Simulate the remaining retries: the movement is one failure away from the limit (20).
        jdbc.update("UPDATE transactions_service.customer_movements SET attempts = 19 WHERE id = ?", id);
        retry(id);
        movements.recover();
        assertEquals("REVIEW_REQUIRED", stage(id));
        assertEquals(MovementOutcome.StatusEnum.PENDING, movements.get(user, id).getStatus());
        retry(id);
        movements.recover();
        verify(accounts, times(2)).applyExact(eq(id), eq(Action.COMMIT), any(), eq("AUD"));

        // Operator procedure (docs/money-movement-recovery.md).
        jdbc.update("""
                UPDATE transactions_service.customer_movements
                SET stage = 'COMPENSATE', attempts = 0, next_attempt = clock_timestamp()
                WHERE id = ? AND stage = 'REVIEW_REQUIRED'
                """, id);
        movements.recover();
        var outcome = movements.get(user, id);
        assertEquals(MovementOutcome.StatusEnum.REJECTED, outcome.getStatus());
        assertEquals("OPERATOR_COMPENSATED", outcome.getReasonCode());
        verify(accounts).applyExact(eq(id), eq(Action.COMPENSATE), any(), eq("AUD"));
        assertEquals(0, charges(id));
        assertEquals(1, lifecycleEvents(id, "REJECTED"));
    }

    @Test
    void aDefiniteCommitRefusalNeedsReviewAtOnce() {
        long user = USER + 105;
        UUID id = movements.submit(user, UUID.randomUUID().toString(), deposit("5.00")).getId();
        approveFraud();
        doThrow(Status.ABORTED.withDescription("Movement reservation missing").asRuntimeException())
                .when(accounts).applyExact(eq(id), eq(Action.COMMIT), any(), eq("AUD"));
        movements.recover();
        assertEquals("REVIEW_REQUIRED", stage(id));
        assertEquals("LEDGER_REFUSED", movements.get(USER + 105, id).getReasonCode());
    }

    @Test
    void anUnexpectedErrorBacksOffInsteadOfBlockingTheWorker() {
        long user = USER + 106;
        UUID id = movements.submit(user, UUID.randomUUID().toString(), deposit("6.00")).getId();
        approveFraud();
        doThrow(new IllegalStateException("Unexpected ledger outcome"))
                .when(accounts).applyExact(eq(id), eq(Action.RESERVE), any(), eq("AUD"));
        movements.recover();
        assertEquals("RESERVE", stage(id));
        assertEquals(1, attempts(id));
        assertEquals("WORKER_ERROR", movements.get(user, id).getReasonCode());
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM transactions_service.customer_movements
                WHERE id = ? AND next_attempt > clock_timestamp() AND last_error LIKE '%Unexpected ledger outcome%'
                """, Integer.class, id));
        verify(accounts, times(1)).applyExact(eq(id), eq(Action.RESERVE), any(), eq("AUD"));
    }

    private void approveFraud() {
        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(decision(true, "approved"));
    }

    private String stage(UUID id) {
        return jdbc.queryForObject("SELECT stage FROM transactions_service.customer_movements WHERE id = ?",
                String.class, id);
    }

    private int attempts(UUID id) {
        return jdbc.queryForObject("SELECT attempts FROM transactions_service.customer_movements WHERE id = ?",
                Integer.class, id);
    }

    private int lifecycleEvents(UUID id, String status) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM transactions_service.event_outbox
                WHERE movement_id = ? AND payload::jsonb->>'status' = ?
                """, Integer.class, id, status);
    }

    private int charges(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM transactions_service.limit_events WHERE reference = ?",
                Integer.class, id.toString());
    }

    private static MovementIntent withdrawal(String amount) {
        return new MovementIntent(MovementIntent.TypeEnum.WITHDRAWAL, new MovementMoney("AUD", amount)).fromAccountId(91L);
    }

    private void retry(UUID id) {
        jdbc.update("UPDATE transactions_service.customer_movements SET next_attempt = clock_timestamp() WHERE id = ?", id);
    }

    private int legacyRows(UUID id) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM transactions_service.transactions WHERE movement_id = ?
                """, Integer.class, id);
    }

    private int pendingEvents(UUID id) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM transactions_service.event_outbox
                WHERE movement_id = ? AND payload::jsonb->>'status' = 'POSTED'
                """,
                Integer.class, id);
    }

    private static FraudCheckResponse decision(boolean approved, String reason) {
        return FraudCheckResponse.newBuilder().setApproved(approved).setReason(reason).build();
    }

    private static MovementIntent deposit(String amount) {
        return new MovementIntent(MovementIntent.TypeEnum.DEPOSIT, new MovementMoney("AUD", amount)).toAccountId(91L);
    }
}
