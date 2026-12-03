package com.banking.transactionsservice.integration;

import com.banking.transactionsservice.client.AccountCurrencyClient;
import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.contract.model.AgentPaymentRequest;
import com.banking.transactionsservice.contract.model.MandateConfirmationRequest;
import com.banking.transactionsservice.contract.model.MandateCreateRequest;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.mandates.MandateRow;
import com.banking.transactionsservice.mandates.MandateService;
import com.banking.transactionsservice.mandates.MandateSigner;
import com.banking.transactionsservice.repository.TransactionRepository;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.InsufficientFundsException;
import com.banking.transactionsservice.service.MovementCoordinator;
import com.banking.transactionsservice.service.MovementCoordinator.Action;
import com.banking.transactionsservice.service.PaymentComplianceService;
import fraud.v1.Fraud.FraudCheckResponse;
import io.grpc.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Mandate-bound agent payments against PostgreSQL with the Flyway migrations (the same environment as
 * {@link CustomerMovementsPostgresTest}). The transfer path is the real one; only the ledger, fraud, compliance and
 * account-currency clients are mocked. Not transactional: the concurrency tests need real commits.
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "MICROSVC_TX_POSTGRES_URL", matches = ".+")
class AgentMandatePostgresTest {
    private static final String T = "transactions_service.";

    @Autowired private MandateService service;
    @Autowired private MandateSigner signer;
    @Autowired private MovementCoordinator coordinator;
    @Autowired private TransactionRepository transactions;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AccountsServiceClient accounts;
    @MockitoBean private AccountCurrencyClient currencies;
    @MockitoBean private FraudServiceClient fraud;
    @MockitoBean private PaymentComplianceService compliance;

    @BeforeEach
    void setUp() {
        when(currencies.currencyOf(anyLong(), any())).thenReturn("AUD");
        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(FraudCheckResponse.newBuilder().setApproved(true).setRiskScore(0.0).setReason("OK").build());
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private static long newUser() {
        return 2_000_000L + Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);
    }

    private static MockHttpServletRequest http(String key) {
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer test");
        if (key != null) request.addHeader("Idempotency-Key", key);
        return request;
    }

    private static MandateCreateRequest terms(String per, String total, int uses, String stepUp, long secondsValid) {
        return new MandateCreateRequest(11L, List.of(201L, 202L), "AUD", per, total, uses,
                OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(secondsValid), "groceries").stepUpThreshold(stepUp);
    }

    private MandateRow mandate(long user, String per, String total, int uses, String stepUp) {
        return service.create(user, terms(per, total, uses, stepUp, 3600), http(null));
    }

    private static AgentPaymentRequest payment(long to, String amount, String run) {
        return new AgentPaymentRequest(to, amount, "AUD", run);
    }

    private MandateService.PaymentOutcome pay(long user, UUID mandate, String amount, String key) {
        return service.pay(user, mandate, payment(201L, amount, "run-" + key), key, http(key));
    }

    private static CodedProblemException refused(Executable call) {
        return assertThrows(CodedProblemException.class, call);
    }

    private static void assertCode(int status, String code, CodedProblemException failure) {
        assertEquals(status, failure.getStatusCode().value(), failure.getReason());
        assertEquals(code, failure.code());
    }

    private int events(UUID mandate, String type) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + T + "agent_mandate_events WHERE mandate_id = ? AND event_type = ?",
                Integer.class, mandate, type);
    }

    private BigDecimal used(UUID mandate) {
        return jdbc.queryForObject("SELECT used_amount FROM " + T + "agent_mandates WHERE id = ?", BigDecimal.class, mandate);
    }

    private int usedCount(UUID mandate) {
        return jdbc.queryForObject("SELECT used_count FROM " + T + "agent_mandates WHERE id = ?", Integer.class, mandate);
    }

    private String status(UUID mandate) {
        return jdbc.queryForObject("SELECT status FROM " + T + "agent_mandates WHERE id = ?", String.class, mandate);
    }

    private int paymentRows(UUID mandate) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + T + "agent_mandate_payments WHERE mandate_id = ?", Integer.class, mandate);
    }

    private void assertUnused(UUID mandate) {
        assertEquals(0, used(mandate).signum());
        assertEquals(0, usedCount(mandate));
        assertEquals(0, paymentRows(mandate));
    }

    // ---- create / read ----------------------------------------------------------------------------------------

    @Test
    void createStoresSignedTermsAndLogsIt() {
        long user = newUser();
        MandateRow created = mandate(user, "100", "300", 5, "50");
        assertEquals("ACTIVE", created.status());
        assertEquals(created.id(), service.get(user, created.id()).id());
        assertEquals(1, events(created.id(), "MANDATE_CREATED"));
        String stored = jdbc.queryForObject("SELECT terms_signature FROM " + T + "agent_mandates WHERE id = ?", String.class, created.id());
        assertEquals(created.termsSignature(), stored);
        assertTrue(signer.verify(service.get(user, created.id()).terms(), stored));
        assertEquals(1, service.list(user).size());
        // Foreign mandates are invisible, not forbidden.
        assertEquals(404, refused(() -> service.get(user + 1, created.id())).getStatusCode().value());
        assertTrue(service.list(user + 1).isEmpty());
    }

    @Test
    void createRefusesRuleViolationsAndAccountsTheCallerCannotUse() {
        long user = newUser();
        var wrongCurrency = terms("100", "300", 5, null, 3600);
        wrongCurrency.setCurrency("USD");
        assertCode(422, "MANDATE_INVALID", refused(() -> service.create(user, wrongCurrency, http(null))));
        var selfPayee = terms("100", "300", 5, null, 3600);
        selfPayee.setPayeeAccountIds(List.of(11L));
        assertCode(422, "MANDATE_INVALID", refused(() -> service.create(user, selfPayee, http(null))));
        assertCode(422, "MANDATE_INVALID", refused(() -> service.create(user, terms("100", "50", 5, null, 3600), http(null))));
        assertCode(422, "MANDATE_INVALID", refused(() -> service.create(user, terms("100", "300", 5, null, -5), http(null))));
        assertCode(422, "MANDATE_INVALID", refused(() -> service.create(user, terms("100", "300", 5, null, 367L * 86400), http(null))));
        // The source account is not the caller's: the currency lookup is the visibility check and answers 404.
        when(currencies.currencyOf(eq(11L), any())).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Account not found"));
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> service.create(user, terms("100", "300", 5, null, 3600), http(null))).getStatusCode().value());
        assertTrue(service.list(user).isEmpty());
    }

    // ---- payment ----------------------------------------------------------------------------------------------

    @Test
    void happyPathMovesMoneyCountsUsageAndLogsIt() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, "50");
        var outcome = pay(user, m.id(), "40", "happy-1");
        assertFalse(outcome.replay());
        assertEquals(TransactionStatus.COMPLETED, outcome.transaction().getStatus());
        assertEquals(11L, outcome.transaction().getFromAccountId());
        assertEquals(201L, outcome.transaction().getToAccountId());
        assertEquals(0, new BigDecimal("40").compareTo(used(m.id())));
        assertEquals(1, usedCount(m.id()));
        assertEquals("ACTIVE", status(m.id()));
        var listed = service.payments(user, m.id());
        assertEquals(1, listed.size());
        assertEquals(outcome.transaction().getId(), listed.getFirst().transactionId());
        assertEquals("run-happy-1", listed.getFirst().agentRunId());
        assertEquals(1, events(m.id(), "PAYMENT_EXECUTED"));
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any());
        verify(accounts, times(1)).applyMovement(any(), eq(Action.COMMIT), any());
    }

    @Test
    void aHeldTransferStillCountsAgainstTheMandate() {
        long user = newUser();
        jdbc.update("INSERT INTO " + T + "customer_limit_overrides (user_id, hold_threshold) VALUES (?, 10.00)", user);
        MandateRow m = mandate(user, "100", "300", 5, null);
        var outcome = pay(user, m.id(), "40", "held-1");
        assertEquals(TransactionStatus.HELD, outcome.transaction().getStatus());
        assertEquals(0, new BigDecimal("40").compareTo(used(m.id())));
        assertEquals(1, usedCount(m.id()));
        verify(accounts, never()).applyMovement(any(), any(), any());
    }

    @Test
    void reachingTheTotalCapExhaustsTheMandate() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "100", 5, null);
        pay(user, m.id(), "100", "cap-1");
        assertEquals("EXHAUSTED", status(m.id()));
        assertEquals(1, events(m.id(), "MANDATE_EXHAUSTED"));
        assertCode(409, "MANDATE_INACTIVE", refused(() -> pay(user, m.id(), "1", "cap-2")));
        assertEquals("EXHAUSTED", service.get(user, m.id()).effectiveStatus(Instant.now()));
    }

    @Test
    void reachingTheUseCapExhaustsTheMandate() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "1000", 2, null);
        pay(user, m.id(), "1", "uses-1");
        pay(user, m.id(), "1", "uses-2");
        assertEquals("EXHAUSTED", status(m.id()));
        assertCode(409, "MANDATE_INACTIVE", refused(() -> pay(user, m.id(), "1", "uses-3")));
    }

    @Test
    void everyRefusalHasItsStatusCodeAndLeavesNoUsage() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "150", 5, null);
        UUID id = m.id();
        assertCode(422, "MANDATE_PAYEE_NOT_ALLOWED", refused(() ->
                service.pay(user, id, payment(999L, "10", "r"), "ref-1", http("ref-1"))));
        var usd = payment(201L, "10", "r");
        usd.setCurrency("USD");
        assertCode(422, "MANDATE_CURRENCY_MISMATCH", refused(() -> service.pay(user, id, usd, "ref-2", http("ref-2"))));
        assertCode(422, "MANDATE_AMOUNT_EXCEEDED", refused(() -> pay(user, id, "100.01", "ref-3")));
        pay(user, id, "100", "ref-4");
        assertCode(422, "MANDATE_TOTAL_EXCEEDED", refused(() -> pay(user, id, "51", "ref-5")));
        assertEquals(4, events(id, "PAYMENT_REFUSED"));
        // The refusal events carry the code and survive (they were written outside the refused payment).
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM " + T + "agent_mandate_events WHERE mandate_id = ? AND detail->>'code' = 'MANDATE_TOTAL_EXCEEDED'",
                Integer.class, id));
        assertEquals(0, new BigDecimal("100").compareTo(used(id)));
        assertEquals(1, usedCount(id));
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any());
    }

    @Test
    void usesExhaustedIsReportedWhenTheStatusLagsTheCounters() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "1000", 3, null);
        // Status is not part of the signed terms; the counters alone must still stop a fourth payment.
        jdbc.update("UPDATE " + T + "agent_mandates SET used_count = max_uses WHERE id = ?", m.id());
        assertCode(409, "MANDATE_USES_EXHAUSTED", refused(() -> pay(user, m.id(), "1", "lag-1")));
    }

    @Test
    void aTamperedMandateIsRefusedWhicheverTermWasEdited() {
        long user = newUser();
        for (String edit : List.of("max_total_amount = 99999", "max_amount_per_payment = 250", "max_uses = 999",
                "payee_account_ids = ARRAY[201, 202, 203]::bigint[]", "step_up_threshold = NULL",
                "valid_until = valid_until + interval '1 day'", "currency = 'USD'", "user_id = user_id")) {
            MandateRow m = mandate(user, "100", "300", 5, "50");
            jdbc.update("UPDATE " + T + "agent_mandates SET " + edit + " WHERE id = ?", m.id());
            if (edit.equals("user_id = user_id")) {
                // Not an edit: control case, still valid.
                assertDoesNotThrow(() -> pay(user, m.id(), "10", "tamper-ok"));
                continue;
            }
            assertCode(409, "MANDATE_TAMPERED", refused(() -> pay(user, m.id(), "10", "tamper-1")), edit);
            assertEquals(1, events(m.id(), "PAYMENT_REFUSED"), edit);
        }
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any());
    }

    private static void assertCode(int status, String code, CodedProblemException failure, String context) {
        assertEquals(status, failure.getStatusCode().value(), context);
        assertEquals(code, failure.code(), context);
    }

    @Test
    void anExpiredMandateIsRefusedAndMarkedExpired() throws Exception {
        long user = newUser();
        MandateRow m = service.create(user, terms("100", "300", 5, null, 3), http(null));
        assertDoesNotThrow(() -> pay(user, m.id(), "10", "exp-0"));
        Thread.sleep(3_300);
        assertEquals("EXPIRED", service.get(user, m.id()).effectiveStatus(Instant.now()));
        assertEquals("ACTIVE", status(m.id()));
        assertCode(409, "MANDATE_EXPIRED", refused(() -> pay(user, m.id(), "10", "exp-1")));
        assertEquals("EXPIRED", status(m.id()));
        assertEquals(1, events(m.id(), "MANDATE_EXPIRED"));
        // A second refusal is MANDATE_EXPIRED again and does not log a second expiry.
        assertCode(409, "MANDATE_EXPIRED", refused(() -> pay(user, m.id(), "10", "exp-2")));
        assertEquals(1, events(m.id(), "MANDATE_EXPIRED"));
        assertCode(409, "MANDATE_EXPIRED", refused(() -> service.confirm(user, m.id(),
                new MandateConfirmationRequest(201L, "10", "run"))));
    }

    @Test
    void revokeStopsPaymentsAndIsIdempotent() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        pay(user, m.id(), "10", "rev-1");
        MandateRow revoked = service.revoke(user, m.id());
        assertEquals("REVOKED", revoked.status());
        assertNotNull(revoked.revokedAt());
        assertEquals(revoked.revokedAt(), service.revoke(user, m.id()).revokedAt());
        assertEquals(1, events(m.id(), "MANDATE_REVOKED"));
        assertCode(409, "MANDATE_INACTIVE", refused(() -> pay(user, m.id(), "10", "rev-2")));
        assertEquals(404, refused(() -> service.revoke(user + 1, m.id())).getStatusCode().value());
        assertEquals("REVOKED", status(m.id()));
        assertEquals(1, usedCount(m.id()));
    }

    @Test
    void aForeignOrUnknownMandateIsNotFound() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        assertCode(404, "MANDATE_NOT_FOUND", refused(() -> pay(user + 1, m.id(), "10", "nf-1")));
        assertCode(404, "MANDATE_NOT_FOUND", refused(() -> pay(user, UUID.randomUUID(), "10", "nf-2")));
        assertCode(404, "MANDATE_NOT_FOUND", refused(() -> service.payments(user + 1, m.id())));
        assertCode(404, "MANDATE_NOT_FOUND", refused(() -> service.confirm(user + 1, m.id(),
                new MandateConfirmationRequest(201L, "10", "run"))));
        assertUnused(m.id());
    }

    @Test
    void badInputIsAFourHundred() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        assertCode(400, "INVALID_INPUT", refused(() -> service.pay(user, m.id(), payment(201L, "10", "r"), null, http(null))));
        assertCode(400, "INVALID_INPUT", refused(() -> service.pay(user, m.id(), payment(201L, "10", "r"), "bad key!", http("bad key!"))));
        assertCode(400, "INVALID_INPUT", refused(() -> service.pay(user, m.id(), payment(201L, "-5", "r"), "in-1", http("in-1"))));
        assertCode(400, "INVALID_INPUT", refused(() -> service.pay(user, m.id(), payment(201L, "1e3", "r"), "in-2", http("in-2"))));
        assertCode(400, "INVALID_INPUT", refused(() -> service.pay(user, m.id(), payment(201L, "5", ""), "in-3", http("in-3"))));
        assertUnused(m.id());
    }

    // ---- step-up ----------------------------------------------------------------------------------------------

    @Test
    void stepUpNeedsAValidBoundUnexpiredToken() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "1000", 10, "50");
        UUID id = m.id();
        assertDoesNotThrow(() -> pay(user, id, "50", "su-below"));
        assertCode(428, "MANDATE_STEP_UP_REQUIRED", refused(() -> pay(user, id, "50.01", "su-1")));

        String token = service.confirm(user, id, new MandateConfirmationRequest(201L, "75", "run-su-2")).token();
        var ok = payment(201L, "75", "run-su-2");
        ok.setConfirmationToken(token);
        assertFalse(service.pay(user, id, ok, "su-2", http("su-2")).replay());

        // Wrong amount, wrong payee, wrong run, wrong mandate, garbage, flipped signature, expired.
        String forTwoHundred = service.confirm(user, id, new MandateConfirmationRequest(201L, "75", "run-su-3")).token();
        var wrongAmount = payment(201L, "76", "run-su-3");
        wrongAmount.setConfirmationToken(forTwoHundred);
        assertCode(422, "MANDATE_CONFIRMATION_INVALID", refused(() -> service.pay(user, id, wrongAmount, "su-3", http("su-3"))));
        var wrongPayee = payment(202L, "75", "run-su-3");
        wrongPayee.setConfirmationToken(forTwoHundred);
        assertCode(422, "MANDATE_CONFIRMATION_INVALID", refused(() -> service.pay(user, id, wrongPayee, "su-4", http("su-4"))));
        var wrongRun = payment(201L, "75", "run-other");
        wrongRun.setConfirmationToken(forTwoHundred);
        assertCode(422, "MANDATE_CONFIRMATION_INVALID", refused(() -> service.pay(user, id, wrongRun, "su-5", http("su-5"))));
        var garbage = payment(201L, "75", "run-su-3");
        garbage.setConfirmationToken("not-a-token");
        assertCode(422, "MANDATE_CONFIRMATION_INVALID", refused(() -> service.pay(user, id, garbage, "su-6", http("su-6"))));
        var flipped = payment(201L, "75", "run-su-3");
        flipped.setConfirmationToken(forTwoHundred.substring(0, forTwoHundred.length() - 2)
                + (forTwoHundred.endsWith("AA") ? "BB" : "AA"));
        assertCode(422, "MANDATE_CONFIRMATION_INVALID", refused(() -> service.pay(user, id, flipped, "su-7", http("su-7"))));
        var expired = payment(201L, "75", "run-su-3");
        expired.setConfirmationToken(signer.issueConfirmation(id, user, 201L, new BigDecimal("75"), "run-su-3",
                Instant.now().minusSeconds(1)));
        assertCode(422, "MANDATE_CONFIRMATION_INVALID", refused(() -> service.pay(user, id, expired, "su-8", http("su-8"))));
        // A token minted for another mandate of the same customer.
        MandateRow other = mandate(user, "100", "1000", 10, "50");
        var otherMandate = payment(201L, "75", "run-su-3");
        otherMandate.setConfirmationToken(service.confirm(user, other.id(), new MandateConfirmationRequest(201L, "75", "run-su-3")).token());
        assertCode(422, "MANDATE_CONFIRMATION_INVALID", refused(() -> service.pay(user, id, otherMandate, "su-9", http("su-9"))));
        // A token minted for another customer's identity cannot be used either.
        var otherUser = payment(201L, "75", "run-su-3");
        otherUser.setConfirmationToken(signer.issueConfirmation(id, user + 1, 201L, new BigDecimal("75"), "run-su-3",
                Instant.now().plusSeconds(60)));
        assertCode(422, "MANDATE_CONFIRMATION_INVALID", refused(() -> service.pay(user, id, otherUser, "su-10", http("su-10"))));
        assertEquals(2, usedCount(id));
    }

    @Test
    void confirmationsAreOnlyIssuedForPayeesOfAnActiveMandate() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "1000", 10, "50");
        assertCode(422, "MANDATE_PAYEE_NOT_ALLOWED", refused(() -> service.confirm(user, m.id(),
                new MandateConfirmationRequest(999L, "75", "run"))));
        assertCode(400, "INVALID_INPUT", refused(() -> service.confirm(user, m.id(),
                new MandateConfirmationRequest(201L, "0", "run"))));
        var token = service.confirm(user, m.id(), new MandateConfirmationRequest(201L, "75", "run"));
        assertTrue(token.expiresAt().isAfter(Instant.now().plusSeconds(240)));
        assertTrue(token.expiresAt().isBefore(Instant.now().plusSeconds(301)));
        assertEquals(1, events(m.id(), "CONFIRMATION_ISSUED"));
        // The bearer token never lands in the audit log.
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + T + "agent_mandate_events WHERE detail::text LIKE ?",
                Integer.class, "%" + token.token().substring(0, 20) + "%"));
        service.revoke(user, m.id());
        assertCode(409, "MANDATE_INACTIVE", refused(() -> service.confirm(user, m.id(),
                new MandateConfirmationRequest(201L, "75", "run"))));
    }

    // ---- idempotency ------------------------------------------------------------------------------------------

    @Test
    void anIdempotentReplayReturnsTheOriginalAndCountsOnce() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        var first = pay(user, m.id(), "30", "idem-1");
        var second = pay(user, m.id(), "30", "idem-1");
        assertFalse(first.replay());
        assertTrue(second.replay());
        assertEquals(first.transaction().getId(), second.transaction().getId());
        assertEquals(0, new BigDecimal("30").compareTo(used(m.id())));
        assertEquals(1, usedCount(m.id()));
        assertEquals(1, paymentRows(m.id()));
        assertEquals(1, events(m.id(), "PAYMENT_EXECUTED"));
        assertEquals(1, transactions.findByUserIdOrderByCreatedAtDesc(user).size());
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any());
        // A replay still works after the mandate is revoked or used up: it returns what already happened.
        service.revoke(user, m.id());
        assertTrue(pay(user, m.id(), "30", "idem-1").replay());
        // The same key for a different payment is a conflict, not a second payment.
        assertCode(409, "IDEMPOTENCY_KEY_REUSED", refused(() -> pay(user, m.id(), "31", "idem-1")));
        assertEquals(1, usedCount(m.id()));
    }

    @Test
    void parallelRetriesOfOneKeyMoveMoneyOnce() throws Exception {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        int threads = 8;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<Long>>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                start.await();
                for (int attempt = 0; attempt < 100; attempt++) {
                    try {
                        return pay(user, m.id(), "30", "parallel-key").transaction().getId();
                    } catch (CodedProblemException busy) {
                        // 503 PAYMENT_IN_PROGRESS, or the transfer path's own retryable 503: retry like a client would.
                        if (busy.getStatusCode().value() != 503) throw busy;
                        Thread.sleep(50);
                    }
                }
                throw new AssertionError("never settled");
            }));
        }
        start.countDown();
        long id = results.getFirst().get();
        for (var result : results) assertEquals(id, result.get());
        pool.shutdown();
        assertEquals(1, usedCount(m.id()));
        assertEquals(0, new BigDecimal("30").compareTo(used(m.id())));
        assertEquals(1, paymentRows(m.id()));
        assertEquals(1, transactions.findByUserIdOrderByCreatedAtDesc(user).size());
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any());
    }

    // ---- concurrency ------------------------------------------------------------------------------------------

    @Test
    void parallelPaymentsCannotExceedTheTotalCap() throws Exception {
        long user = newUser();
        MandateRow m = mandate(user, "100", "500", 100, null);
        int threads = 8;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var accepted = new AtomicInteger();
        var refusals = new ArrayList<String>();
        var results = new ArrayList<Future<?>>();
        for (int i = 0; i < threads; i++) {
            String key = "race-" + i;
            results.add(pool.submit(() -> {
                start.await();
                try {
                    pay(user, m.id(), "100", key);
                    accepted.incrementAndGet();
                } catch (CodedProblemException refusal) {
                    synchronized (refusals) { refusals.add(refusal.code()); }
                }
                return null;
            }));
        }
        start.countDown();
        for (var result : results) result.get();
        pool.shutdown();

        assertEquals(5, accepted.get(), refusals.toString());
        assertEquals(3, refusals.size());
        // Once the fifth payment reserves the last of the allowance the status flips, so latecomers see
        // INACTIVE (status is checked before the total); before that they see TOTAL_EXCEEDED.
        refusals.forEach(code -> assertTrue(code.equals("MANDATE_INACTIVE") || code.equals("MANDATE_TOTAL_EXCEEDED"), code));
        assertEquals(0, new BigDecimal("500").compareTo(used(m.id())));
        assertEquals(5, usedCount(m.id()));
        assertEquals(5, paymentRows(m.id()));
        assertEquals("EXHAUSTED", status(m.id()));
        assertEquals(5, transactions.findByUserIdOrderByCreatedAtDesc(user).size());
        verify(accounts, times(5)).applyMovement(any(), eq(Action.RESERVE), any());
    }

    @Test
    void parallelPaymentsCannotExceedTheUseCap() throws Exception {
        long user = newUser();
        MandateRow m = mandate(user, "100", "10000", 3, null);
        int threads = 8;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var accepted = new AtomicInteger();
        var results = new ArrayList<Future<?>>();
        for (int i = 0; i < threads; i++) {
            String key = "uses-race-" + i;
            results.add(pool.submit(() -> {
                start.await();
                try {
                    pay(user, m.id(), "1", key);
                    accepted.incrementAndGet();
                } catch (CodedProblemException refusal) {
                    assertTrue(refusal.code().equals("MANDATE_INACTIVE") || refusal.code().equals("MANDATE_USES_EXHAUSTED"));
                }
                return null;
            }));
        }
        start.countDown();
        for (var result : results) result.get();
        pool.shutdown();
        assertEquals(3, accepted.get());
        assertEquals(3, usedCount(m.id()));
    }

    // ---- transfer failures ------------------------------------------------------------------------------------

    @Test
    void aRefusedTransferReleasesTheReservation() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "100", 5, null);
        doThrow(new InsufficientFundsException("no funds")).doNothing().when(accounts).applyMovement(any(), eq(Action.RESERVE), any());
        assertCode(400, "INSUFFICIENT_FUNDS", refused(() -> pay(user, m.id(), "100", "fail-1")));
        // The reservation would have exhausted the mandate; its release brings it back.
        assertUnused(m.id());
        assertEquals("ACTIVE", status(m.id()));
        assertEquals(1, events(m.id(), "PAYMENT_REFUSED"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM " + T + "agent_mandate_events WHERE mandate_id = ? AND detail->>'code' = 'INSUFFICIENT_FUNDS'",
                Integer.class, m.id()));
        // The allowance is intact and the same key can be retried.
        assertFalse(pay(user, m.id(), "100", "fail-1").replay());
        assertEquals("EXHAUSTED", status(m.id()));
        assertEquals(1, usedCount(m.id()));
    }

    @Test
    void theTransferPathsOwnRefusalsApplyAndReleaseTheReservation() {
        long user = newUser();
        jdbc.update("INSERT INTO " + T + "customer_limit_overrides (user_id, per_transaction_max) VALUES (?, 20.00)", user);
        MandateRow m = mandate(user, "100", "300", 5, null);
        var limit = refused(() -> pay(user, m.id(), "40", "tp-1"));
        assertCode(422, "LIMIT_EXCEEDED", limit);
        assertUnused(m.id());

        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(FraudCheckResponse.newBuilder().setApproved(false).setRiskScore(0.9).setReason("velocity").build());
        assertCode(422, "FRAUD_REJECTED", refused(() -> pay(user, m.id(), "10", "tp-2")));
        assertUnused(m.id());
        assertEquals(2, events(m.id(), "PAYMENT_REFUSED"));
        verify(accounts, never()).applyMovement(any(), any(), any());
    }

    @Test
    void anUnknownTransferOutcomeKeepsTheReservationUntilTheKeyIsRetried() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        doThrow(Status.UNAVAILABLE.asRuntimeException()).doNothing().when(accounts).applyMovement(any(), eq(Action.COMMIT), any());
        var pending = refused(() -> pay(user, m.id(), "30", "unk-1"));
        assertCode(503, "PAYMENT_IN_PROGRESS", pending);
        // The transfer is recorded PENDING and may still complete: the allowance stays reserved.
        assertEquals(1, usedCount(m.id()));
        assertEquals(1, paymentRows(m.id()));
        assertEquals(0, events(m.id(), "PAYMENT_REFUSED"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + T + "agent_mandate_payments WHERE mandate_id = ? AND transaction_id IS NOT NULL",
                Integer.class, m.id()));
        // While the transfer is unresolved a retry waits instead of moving money again.
        assertCode(503, "PAYMENT_IN_PROGRESS", refused(() -> pay(user, m.id(), "30", "unk-1")));
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any());

        coordinator.reconcilePendingMovements();
        var settled = pay(user, m.id(), "30", "unk-1");
        assertEquals(TransactionStatus.COMPLETED, settled.transaction().getStatus());
        assertEquals(1, usedCount(m.id()));
        assertEquals(1, paymentRows(m.id()));
        assertEquals(1, events(m.id(), "PAYMENT_EXECUTED"));
        assertEquals(1, service.payments(user, m.id()).size());
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any());
        assertTrue(pay(user, m.id(), "30", "unk-1").replay());
    }

    @Test
    void anOrphanedReservationIsTakenOverByARetryAfterTheClaimExpires() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        // Simulate an attempt that reserved and then died before the transfer: nothing moved, no transaction row.
        jdbc.update("UPDATE " + T + "agent_mandates SET used_amount = 30, used_count = 1 WHERE id = ?", m.id());
        jdbc.update("""
                INSERT INTO transactions_service.agent_mandate_payments
                    (mandate_id, transaction_id, amount, to_account_id, agent_run_id, idempotency_key, created_at, claimed_at)
                VALUES (?, NULL, 30, 201, 'run-orphan-1', 'orphan-1', now(), now())
                """, m.id());
        assertCode(503, "PAYMENT_IN_PROGRESS", refused(() -> pay(user, m.id(), "30", "orphan-1")));
        jdbc.update("UPDATE " + T + "agent_mandate_payments SET claimed_at = now() - interval '5 minutes' WHERE mandate_id = ?", m.id());
        var done = pay(user, m.id(), "30", "orphan-1");
        assertFalse(done.replay());
        assertEquals(TransactionStatus.COMPLETED, done.transaction().getStatus());
        assertEquals(1, usedCount(m.id()));
        assertEquals(0, new BigDecimal("30").compareTo(used(m.id())));
    }

    @Test
    void anOrphanedReservationOfARevokedMandateIsReleasedNotCompleted() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        jdbc.update("UPDATE " + T + "agent_mandates SET used_amount = 30, used_count = 1 WHERE id = ?", m.id());
        jdbc.update("""
                INSERT INTO transactions_service.agent_mandate_payments
                    (mandate_id, transaction_id, amount, to_account_id, agent_run_id, idempotency_key, created_at, claimed_at)
                VALUES (?, NULL, 30, 201, 'run-orphan-2', 'orphan-2', now() - interval '5 minutes', now() - interval '5 minutes')
                """, m.id());
        service.revoke(user, m.id());
        assertCode(409, "MANDATE_INACTIVE", refused(() -> pay(user, m.id(), "30", "orphan-2")));
        assertUnused(m.id());
        verify(accounts, never()).applyMovement(any(), any(), any());
    }

    // ---- database guarantees ----------------------------------------------------------------------------------

    @Test
    void theEventLogIsAppendOnly() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        for (String sql : List.of("UPDATE " + T + "agent_mandate_events SET event_type = 'X'",
                "DELETE FROM " + T + "agent_mandate_events",
                "TRUNCATE " + T + "agent_mandate_events")) {
            var failure = assertThrows(DataAccessException.class, () -> jdbc.execute(sql), sql);
            assertTrue(String.valueOf(failure.getMostSpecificCause().getMessage()).contains("append-only"), sql);
        }
        assertEquals(1, events(m.id(), "MANDATE_CREATED"));
    }

    @Test
    void theDatabaseRefusesUsageBeyondTheCaps() {
        long user = newUser();
        MandateRow m = mandate(user, "100", "300", 5, null);
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE " + T + "agent_mandates SET used_amount = 300.0001 WHERE id = ?", m.id()));
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE " + T + "agent_mandates SET used_count = 6 WHERE id = ?", m.id()));
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE " + T + "agent_mandates SET status = 'BOGUS' WHERE id = ?", m.id()));
    }
}
