package com.banking.transactionsservice.integration;

import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.dto.TransferRequest;
import com.banking.transactionsservice.dto.WithdrawRequest;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.fx.FxQuoteService;
import com.banking.transactionsservice.limits.LimitExceededException;
import com.banking.transactionsservice.limits.LimitType;
import com.banking.transactionsservice.repository.TransactionRepository;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.CrossCurrencyUnsupportedException;
import com.banking.transactionsservice.service.MovementCoordinator;
import com.banking.transactionsservice.service.MovementCoordinator.Action;
import com.banking.transactionsservice.service.PaymentComplianceService;
import com.banking.transactionsservice.service.TransactionService;
import com.banking.transactionsservice.service.TransferHoldService;
import fraud.v1.Fraud.FraudCheckResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Runs against H2 by default and against Postgres when MICROSVC_TX_POSTGRES_URL is set (with Flyway
 * migrations applied). Not transactional: the concurrency tests need real commits.
 */
@SpringBootTest
@ActiveProfiles("test")
class LimitsAndHoldsIntegrationTest {
    private static final BigDecimal THOUSAND = new BigDecimal("1000.00");
    private static final long ADMIN = 9001L;

    @Autowired private MovementCoordinator coordinator;
    @Autowired private TransactionService transactions;
    @Autowired private TransferHoldService holds;
    @Autowired private TransactionRepository repository;
    @Autowired private FxQuoteService quotes;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AccountsServiceClient accounts;
    @MockitoBean private com.banking.transactionsservice.client.AccountCurrencyClient currencies;
    @MockitoBean private FraudServiceClient fraud;
    @MockitoBean private PaymentComplianceService compliance;

    @BeforeEach
    void setUp() {
        when(currencies.currencyOf(anyLong(), any())).thenReturn("AUD");
        // Accounts used by the FX tests below: 62 and 72 hold JPY, 81 holds JPY.
        when(currencies.currencyOf(eq(62L), any())).thenReturn("JPY");
        when(currencies.currencyOf(eq(72L), any())).thenReturn("JPY");
        when(currencies.currencyOf(eq(81L), any())).thenReturn("JPY");
        when(currencies.currencyOf(eq(91L), any())).thenReturn("USD");
        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(FraudCheckResponse.newBuilder().setApproved(true).setRiskScore(0.0).setReason("OK").build());
    }

    private static long newUser() {
        return 1_000_000L + Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);
    }

    private void override(long user, String column, Object value) {
        jdbc.update("INSERT INTO transactions_service.customer_limit_overrides (user_id, " + column + ") VALUES (?, ?)", user, value);
    }

    private TransferRequest transfer(long from, long to, String amount) {
        return new TransferRequest(from, to, new BigDecimal(amount).doubleValue(), "limits test");
    }

    private int usageRows(long user) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM transactions_service.limit_events WHERE user_id = ?", Integer.class, user);
    }

    @Test
    void parallelWithdrawalsCannotBothPassTheDailyLimit() throws Exception {
        long user = newUser();
        jdbc.update("""
                INSERT INTO transactions_service.customer_limit_overrides
                    (user_id, daily_limit, per_transaction_max, velocity_count, velocity_window_seconds)
                VALUES (?, 5000.00, 5000.00, 1000, 600)
                """, user);
        int threads = 12;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var accepted = new AtomicInteger();
        var rejected = new AtomicInteger();
        var results = new ArrayList<Future<?>>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                start.await();
                try {
                    coordinator.execute(new Transaction(user, 501L, null, THOUSAND,
                            Transaction.TransactionType.WITHDRAWAL, "parallel"));
                    accepted.incrementAndGet();
                } catch (LimitExceededException limit) {
                    assertEquals(LimitType.DAILY, limit.type());
                    rejected.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (var result : results) result.get();
        pool.shutdown();

        assertEquals(5, accepted.get());
        assertEquals(threads - 5, rejected.get());
        assertEquals(5, usageRows(user));
        assertEquals(5, repository.findByUserIdOrderByCreatedAtDesc(user).size());
        // A rejected movement is stopped before the ledger is asked to hold anything.
        verify(accounts, times(5)).applyMovement(any(), eq(Action.RESERVE), argThat(movement -> movement.userId() == user));
    }

    @Test
    void aLedgerRejectionDoesNotConsumeTheDailyLimit() {
        long user = newUser();
        override(user, "daily_limit", new BigDecimal("1000.00"));
        doThrow(new com.banking.transactionsservice.service.InsufficientFundsException("no funds"))
                .doNothing().when(accounts).applyMovement(any(), eq(Action.RESERVE), any());
        assertThrows(com.banking.transactionsservice.service.InsufficientFundsException.class, () -> coordinator.execute(
                new Transaction(user, 501L, null, THOUSAND, Transaction.TransactionType.WITHDRAWAL, "no funds")));
        assertEquals(0, usageRows(user));
        // The full limit is still available.
        coordinator.execute(new Transaction(user, 501L, null, THOUSAND, Transaction.TransactionType.WITHDRAWAL, "retry"));
        assertEquals(1, usageRows(user));
    }

    @Test
    void depositsAreNotOutboundAndAreNeverLimited() {
        long user = newUser();
        override(user, "daily_limit", new BigDecimal("10.00"));
        coordinator.execute(new Transaction(user, null, 502L, THOUSAND, Transaction.TransactionType.DEPOSIT, "in"));
        assertEquals(0, usageRows(user));
    }

    @Test
    void transferAbovePerTransactionMaxIsRejectedBeforeFraudAndLedger() {
        long user = newUser();
        override(user, "per_transaction_max", new BigDecimal("500.00"));
        var failure = assertThrows(LimitExceededException.class,
                () -> transactions.transfer(transfer(11, 12, "500.01"), user, null));
        assertEquals(LimitType.PER_TRANSACTION, failure.type());
        verifyNoInteractions(fraud, accounts);
    }

    @Test
    void largeTransferIsHeldThenReleasedExactlyOnceAndChargedAtRelease() throws Exception {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("100.00"));

        var held = transactions.transfer(transfer(21, 22, "150.00"), user, null);
        assertEquals(TransactionStatus.HELD, held.getStatus());
        verify(accounts, never()).applyMovement(any(), any(), any());
        assertEquals(0, usageRows(user));

        int threads = 6;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var released = new AtomicInteger();
        var conflicts = new AtomicInteger();
        var results = new ArrayList<Future<?>>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                start.await();
                try {
                    holds.release(held.getId(), ADMIN);
                    released.incrementAndGet();
                } catch (CodedProblemException notHeld) {
                    assertEquals("NOT_HELD", notHeld.code());
                    conflicts.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (var result : results) result.get();
        pool.shutdown();

        assertEquals(1, released.get());
        assertEquals(threads - 1, conflicts.get());
        assertEquals(TransactionStatus.COMPLETED, repository.findById(held.getId()).orElseThrow().getStatus());
        assertEquals(1, usageRows(user));
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any());
        verify(accounts, times(1)).applyMovement(any(), eq(Action.COMMIT), any());
    }

    @Test
    void rejectingAHeldTransferCancelsItWithoutMovingMoney() {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("100.00"));
        var held = transactions.transfer(transfer(31, 32, "150.00"), user, null);

        assertEquals(TransactionStatus.CANCELLED, holds.reject(held.getId(), ADMIN).getStatus());
        assertEquals("NOT_HELD", assertThrows(CodedProblemException.class, () -> holds.release(held.getId(), ADMIN)).code());
        assertEquals("NOT_HELD", assertThrows(CodedProblemException.class, () -> holds.reject(held.getId(), ADMIN)).code());
        verify(accounts, never()).applyMovement(any(), any(), any());
    }

    @Test
    void aReleaseThatBreachesALimitLeavesTheTransferHeld() {
        long user = newUser();
        jdbc.update("""
                INSERT INTO transactions_service.customer_limit_overrides (user_id, hold_threshold, daily_limit)
                VALUES (?, 100.00, 120.00)
                """, user);
        var held = transactions.transfer(transfer(41, 42, "150.00"), user, null);
        assertEquals(TransactionStatus.HELD, held.getStatus());

        var failure = assertThrows(LimitExceededException.class, () -> holds.release(held.getId(), ADMIN));
        assertEquals(LimitType.DAILY, failure.type());
        assertEquals(TransactionStatus.HELD, repository.findById(held.getId()).orElseThrow().getStatus());
        // The operator can still reject it.
        assertEquals(TransactionStatus.CANCELLED, holds.reject(held.getId(), ADMIN).getStatus());
    }

    @Test
    void heldTransferReplaysWithTheSameIdempotencyKey() {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("100.00"));
        var request = mock(jakarta.servlet.http.HttpServletRequest.class);
        when(request.getHeader("Idempotency-Key")).thenReturn("hold-" + UUID.randomUUID());
        var first = transactions.transfer(transfer(51, 52, "150.00"), user, request);
        var second = transactions.transfer(transfer(51, 52, "150.00"), user, request);
        assertEquals(TransactionStatus.HELD, first.getStatus());
        assertEquals(first.getId(), second.getId());
    }

    private static org.mockito.ArgumentMatcher<MovementCoordinator.Fx> fxLeg(String credit, String creditCurrency, UUID quote) {
        return fx -> fx != null && fx.creditAmount().compareTo(new BigDecimal(credit)) == 0
                && fx.creditCurrency().equals(creditCurrency) && fx.quoteId().equals(quote);
    }

    @Test
    void aQuotedTransferSendsBothLegsToTheLedgerAndConsumesTheQuote() {
        long user = newUser();
        var quote = quotes.quote(user, "AUD", "JPY");
        var request = transfer(71, 72, "100.00");
        request.setQuoteId(quote.id());

        var response = transactions.transfer(request, user, null);

        assertEquals(Transaction.TransactionStatus.COMPLETED, response.getStatus());
        Transaction saved = repository.findById(response.getId()).orElseThrow();
        assertEquals(quote.id(), saved.getFxQuoteId());
        assertEquals(0, quote.rate().compareTo(saved.getFxRate()));
        assertEquals("AUD", saved.getFxSourceCurrency());
        assertEquals("JPY", saved.getFxTargetCurrency());
        assertEquals(new BigDecimal("100.00"), saved.getAmount());
        assertEquals(0, new BigDecimal("9800").compareTo(saved.getFxConvertedAmount()));
        // The response carries both legs.
        assertEquals("9800", response.getFxConvertedAmount());
        assertEquals("AUD", response.getFxSourceCurrency());
        assertEquals("JPY", response.getFxTargetCurrency());
        // RESERVE and COMMIT both carry the credit leg, the same quote and the applied rate.
        for (Action action : new Action[] {Action.RESERVE, Action.COMMIT}) {
            verify(accounts).applyMovement(any(), eq(action),
                    argThat(movement -> movement.amount().compareTo(new BigDecimal("100.00")) == 0),
                    argThat(fxLeg("9800.00", "JPY", quote.id())));
        }
        verify(accounts, never()).applyMovement(any(), any(), any());
        assertEquals(1, usageRows(user));

        // The event carries both legs.
        String payload = jdbc.queryForObject("""
                SELECT payload FROM transactions_service.event_outbox WHERE transaction_id = ?""", String.class,
                saved.getId());
        assertTrue(payload.contains("\"currency\":\"AUD\""), payload);
        assertTrue(payload.contains("\"credit_amount\":\"9800\""), payload);
        assertTrue(payload.contains("\"credit_currency\":\"JPY\""), payload);
        assertTrue(payload.contains("\"fx_quote_id\":\"" + quote.id() + "\""), payload);

        // Single use.
        var reuse = transfer(71, 72, "100.00");
        reuse.setQuoteId(quote.id());
        assertEquals("FX_QUOTE_ALREADY_USED",
                assertThrows(CodedProblemException.class, () -> transactions.transfer(reuse, user, null)).code());
    }

    @Test
    void anExpiredQuoteIsRefusedAndNothingMoves() {
        long user = newUser();
        var quote = quotes.quote(user, "AUD", "JPY");
        jdbc.update("UPDATE transactions_service.fx_quotes SET expires_at = ? WHERE id = ?",
                java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1), quote.id());
        var request = transfer(73, 74, "100.00");
        request.setQuoteId(quote.id());
        var failure = assertThrows(CodedProblemException.class, () -> transactions.transfer(request, user, null));
        assertEquals("FX_QUOTE_EXPIRED", failure.code());
        verifyNoInteractions(accounts);
    }

    @Test
    void aLedgerRefusalOfAQuotedTransferLeavesTheQuoteAndTheLimitUntouched() {
        long user = newUser();
        var quote = quotes.quote(user, "AUD", "JPY");
        doThrow(new CodedProblemException(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                "FX_QUOTE_CURRENCY_MISMATCH", "ledger said no"))
                .when(accounts).applyMovement(any(), eq(Action.RESERVE), any(), any());
        var request = transfer(75, 76, "100.00");
        request.setQuoteId(quote.id());

        assertEquals("FX_QUOTE_CURRENCY_MISMATCH",
                assertThrows(CodedProblemException.class, () -> transactions.transfer(request, user, null)).code());
        // The consumption rolled back with the failed reservation, so the lock is still good.
        quotes.validate(quote.id(), user);
        assertEquals(0, usageRows(user));
        assertEquals(0, repository.findByUserIdOrderByCreatedAtDesc(user).size());
    }

    @Test
    void anUnquotedCrossCurrencyTransferStillReportsCrossCurrencyUnsupported() {
        long user = newUser();
        doThrow(new CrossCurrencyUnsupportedException()).when(accounts)
                .applyMovement(any(), eq(Action.RESERVE), any());
        var failure = assertThrows(CodedProblemException.class,
                () -> transactions.transfer(transfer(77, 72, "100.00"), user, null));
        assertEquals("CROSS_CURRENCY_UNSUPPORTED", failure.code());
        assertEquals(422, failure.getStatusCode().value());
        assertEquals(0, usageRows(user));
    }

    @Test
    void aHeldQuotedTransferConsumesItsQuoteWhenHeldAndHonoursTheRateAtRelease() {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("50.00"));
        var quote = quotes.quote(user, "AUD", "JPY");
        var request = transfer(78, 72, "100.00");
        request.setQuoteId(quote.id());

        var held = transactions.transfer(request, user, null);

        assertEquals(TransactionStatus.HELD, held.getStatus());
        verifyNoInteractions(accounts);
        // Consumed when held: it cannot back a second transfer.
        var again = transfer(78, 72, "100.00");
        again.setQuoteId(quote.id());
        assertEquals("FX_QUOTE_ALREADY_USED",
                assertThrows(CodedProblemException.class, () -> transactions.transfer(again, user, null)).code());
        // The hold outlives the 30 second lock; release still settles at the recorded rate.
        jdbc.update("UPDATE transactions_service.fx_quotes SET expires_at = ? WHERE id = ?",
                java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).minusHours(1), quote.id());

        assertEquals(TransactionStatus.COMPLETED, holds.release(held.getId(), ADMIN).getStatus());
        verify(accounts).applyMovement(any(), eq(Action.RESERVE), any(), argThat(fxLeg("9800.00", "JPY", quote.id())));
        verify(accounts).applyMovement(any(), eq(Action.COMMIT), any(), argThat(fxLeg("9800.00", "JPY", quote.id())));
    }

    @Test
    void theCreditLegSurvivesRecoveryOfAPostThatFailedAfterTheReservation() {
        long user = newUser();
        var quote = quotes.quote(user, "AUD", "JPY");
        var request = transfer(79, 72, "100.00");
        request.setQuoteId(quote.id());
        doNothing().doAnswer(call -> {
            throw io.grpc.Status.UNAVAILABLE.asRuntimeException();
        }).when(accounts).applyMovement(any(), any(), any(), any());

        var failure = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> transactions.transfer(request, user, null));
        assertEquals(503, failure.getStatusCode().value());
        var decision = jdbc.queryForMap("""
                SELECT state, fx_credit_amount, fx_credit_currency, fx_debit_currency, fx_quote_id
                FROM transactions_service.movement_decisions WHERE user_id = ?""", user);
        assertEquals("READY_TO_POST", decision.get("STATE"));
        assertEquals(0, new BigDecimal("9800.00").compareTo((BigDecimal) decision.get("FX_CREDIT_AMOUNT")));
        assertEquals("JPY", decision.get("FX_CREDIT_CURRENCY"));
        assertEquals("AUD", decision.get("FX_DEBIT_CURRENCY"));

        doNothing().when(accounts).applyMovement(any(), any(), any(), any());
        coordinator.reconcilePendingMovements();
        verify(accounts, atLeastOnce()).applyMovement(any(), eq(Action.COMMIT), any(),
                argThat(fxLeg("9800.00", "JPY", quote.id())));
        assertEquals(TransactionStatus.COMPLETED, repository.findByUserIdOrderByCreatedAtDesc(user).getFirst().getStatus());
    }

    @Test
    void fxAmountMustFitTheSourceCurrencyMinorUnit() {
        long user = newUser();
        var quote = quotes.quote(user, "JPY", "AUD");
        var request = transfer(81, 82, "100.50");
        request.setQuoteId(quote.id());
        assertEquals("AMOUNT_PRECISION",
                assertThrows(CodedProblemException.class, () -> transactions.transfer(request, user, null)).code());
    }

    @Test
    void anAmountWithTooManyDecimalsIsRejectedNotRounded() {
        long user = newUser();
        // 10.005 AUD would round to 10.01 and 1000.004 JPY to 1000.00 if anything rounded before checking.
        var aud = transfer(78, 72, "10.005");
        aud.setQuoteId(quotes.quote(user, "AUD", "JPY").id());
        assertEquals("AMOUNT_PRECISION",
                assertThrows(CodedProblemException.class, () -> transactions.transfer(aud, user, null)).code());
        var jpy = transfer(81, 82, "1000.004");
        jpy.setQuoteId(quotes.quote(user, "JPY", "AUD").id());
        assertEquals("AMOUNT_PRECISION",
                assertThrows(CodedProblemException.class, () -> transactions.transfer(jpy, user, null)).code());
        // The same goes for a plain same-currency transfer.
        assertEquals("AMOUNT_PRECISION", assertThrows(CodedProblemException.class,
                () -> transactions.transfer(transfer(101, 102, "10.005"), user, null)).code());
        verifyNoInteractions(accounts);
    }

    @Test
    void aHeldFxTransferIsCancelledNotSettledOnceItsLockedRateIsTooOld() {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("50.00"));
        var quote = quotes.quote(user, "AUD", "JPY");
        var request = transfer(78, 72, "100.00");
        request.setQuoteId(quote.id());
        var held = transactions.transfer(request, user, null);
        assertEquals(TransactionStatus.HELD, held.getStatus());
        // The default bound is 24 hours: a hold from 25 hours ago has a stale rate.
        jdbc.update("UPDATE transactions_service.transactions SET created_at = ? WHERE id = ?",
                java.time.LocalDateTime.now().minusHours(25), held.getId());

        var failure = assertThrows(CodedProblemException.class, () -> holds.release(held.getId(), ADMIN));

        assertEquals("FX_HELD_RATE_EXPIRED", failure.code());
        assertEquals(422, failure.getStatusCode().value());
        assertEquals(TransactionStatus.CANCELLED, repository.findById(held.getId()).orElseThrow().getStatus());
        verifyNoInteractions(accounts);
        // Cancelled, so it cannot be released (or released again) afterwards.
        assertEquals("NOT_HELD",
                assertThrows(CodedProblemException.class, () -> holds.release(held.getId(), ADMIN)).code());
    }

    @Test
    void aHeldFxTransferWithinTheRateAgeStillReleases() {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("50.00"));
        var quote = quotes.quote(user, "AUD", "JPY");
        var request = transfer(78, 72, "100.00");
        request.setQuoteId(quote.id());
        var held = transactions.transfer(request, user, null);
        jdbc.update("UPDATE transactions_service.transactions SET created_at = ? WHERE id = ?",
                java.time.LocalDateTime.now().minusHours(23), held.getId());

        assertEquals(TransactionStatus.COMPLETED, holds.release(held.getId(), ADMIN).getStatus());
    }

    @Test
    void aQuoteForCurrenciesTheAccountsDoNotHoldIsRejected() {
        long user = newUser();
        var quote = quotes.quote(user, "AUD", "JPY");
        var request = transfer(101, 102, "100.00"); // both accounts hold AUD
        request.setQuoteId(quote.id());
        assertEquals("FX_QUOTE_CURRENCY_MISMATCH",
                assertThrows(CodedProblemException.class, () -> transactions.transfer(request, user, null)).code());
        verifyNoInteractions(accounts);
    }

    @Test
    void legacyLimitsUseTheSourceAccountCurrencyNotAlwaysAud() {
        // Account 91 holds USD: 1,000 USD is about 1,538 AUD at the configured 0.65 AUD/USD mid rate.
        long user = newUser();
        override(user, "daily_limit", new BigDecimal("1500.00"));
        var failure = assertThrows(LimitExceededException.class,
                () -> transactions.withdraw(new WithdrawRequest(91L, 1000.00, "usd"), user, null));
        assertEquals(LimitType.DAILY, failure.type());
        // The same number in AUD is within the limit.
        transactions.withdraw(new WithdrawRequest(92L, 1000.00, "aud"), user, null);
        var saved = repository.findByUserIdOrderByCreatedAtDesc(user).getFirst();
        assertEquals("AUD", saved.getSourceCurrency());
        assertEquals(1, usageRows(user));
    }

    @Test
    void largeWithdrawalsAreHeldAndReleasedLikeTransfers() {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("100.00"));
        var held = transactions.withdraw(new WithdrawRequest(111L, 150.00, "big"), user, null);
        assertEquals(TransactionStatus.HELD, held.getStatus());
        verify(accounts, never()).applyMovement(any(), any(), any());
        assertEquals(TransactionStatus.COMPLETED, holds.release(held.getId(), ADMIN).getStatus());
        var row = repository.findById(held.getId()).orElseThrow();
        assertEquals(ADMIN, row.getResolvedBy());
        assertEquals(1, usageRows(user));
    }

    @Test
    void holdAndRejectEmitOutboxEventsAndRecordTheOperator() {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("100.00"));
        var held = transactions.transfer(transfer(121, 122, "150.00"), user, null);
        assertEquals(1, outboxRows(held.getId()));
        holds.reject(held.getId(), ADMIN);
        assertEquals(2, outboxRows(held.getId()));
        assertEquals(ADMIN, repository.findById(held.getId()).orElseThrow().getResolvedBy());
    }

    private int outboxRows(long transactionId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM transactions_service.event_outbox WHERE transaction_id = ?",
                Integer.class, transactionId);
    }

    @Test
    void aCustomerCannotCancelATransferWhileItIsBeingReleased() {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("100.00"));
        var held = transactions.transfer(transfer(131, 132, "150.00"), user, null);
        // A customer cancel before release is not possible either: only PENDING rows cancel.
        assertEquals(409, assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> transactions.cancelTransaction(held.getId(), user)).getStatusCode().value());

        // Mid-release: claimed, movement not finished.
        assertEquals(1, repository.claimHeld(held.getId(), ADMIN, TransactionStatus.HELD, TransactionStatus.PENDING));
        assertEquals(409, assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> transactions.cancelTransaction(held.getId(), user)).getStatusCode().value());
        assertEquals(TransactionStatus.PENDING, repository.findById(held.getId()).orElseThrow().getStatus());
        // A second claim loses, and the claim can be undone.
        assertEquals(0, repository.claimHeld(held.getId(), ADMIN, TransactionStatus.HELD, TransactionStatus.PENDING));
        assertEquals(1, repository.revertClaim(held.getId(), TransactionStatus.HELD, TransactionStatus.PENDING));
        assertEquals(TransactionStatus.HELD, repository.findById(held.getId()).orElseThrow().getStatus());
    }

    @Test
    void aFailedReleaseGoesBackToHeldEvenWhenTheErrorIsA503() {
        long user = newUser();
        override(user, "hold_threshold", new BigDecimal("100.00"));
        var held = transactions.transfer(transfer(141, 142, "150.00"), user, null);
        // The reservation and the compensation both fail: the coordinator reports "requires reconciliation" (503),
        // although its reservation transaction rolled back and nothing references the row.
        doAnswer(call -> {
            throw io.grpc.Status.UNAVAILABLE.asRuntimeException();
        }).when(accounts).applyMovement(any(), any(), any());
        var failure = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> holds.release(held.getId(), ADMIN));
        assertEquals(503, failure.getStatusCode().value());
        var row = repository.findById(held.getId()).orElseThrow();
        assertEquals(TransactionStatus.HELD, row.getStatus());
        assertNull(row.getResolvedBy());

        // It can be released once the ledger is back.
        doNothing().when(accounts).applyMovement(any(), any(), any());
        assertEquals(TransactionStatus.COMPLETED, holds.release(held.getId(), ADMIN).getStatus());
    }

    @Test
    void aLimitRefusalFinalizesTheDecisionWithoutCallingTheLedger() {
        long user = newUser();
        override(user, "daily_limit", new BigDecimal("500.00"));
        assertThrows(LimitExceededException.class, () -> coordinator.execute(
                new Transaction(user, 151L, null, THOUSAND, Transaction.TransactionType.WITHDRAWAL, "over")));
        verifyNoInteractions(accounts); // in particular, no COMPENSATE for a reservation never made
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM transactions_service.movement_decisions
                WHERE user_id = ? AND state = 'ABORTED' AND finalized
                """, Integer.class, user));
    }
}
