package com.banking.transactionsservice.integration;

import com.banking.transactionsservice.client.AccountCurrencyClient;
import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.dto.TransferRequest;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.fx.FxQuoteService;
import com.banking.transactionsservice.repository.TransactionRepository;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.MovementCoordinator.Action;
import com.banking.transactionsservice.service.PaymentComplianceService;
import com.banking.transactionsservice.service.TransactionService;
import fraud.v1.Fraud.FraudCheckResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Quote consumption and the cross-currency movement against a real Postgres (Flyway migrations V1 to V14). The
 * ledger is mocked: its own posting is covered by accounts-service's CrossCurrencyPostgresTest.
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "MICROSVC_TX_POSTGRES_URL", matches = ".+")
class CrossCurrencyQuotePostgresTest {
    private static final long AUD_ACCOUNT = 4101L;
    private static final long JPY_ACCOUNT = 4102L;

    @Autowired private TransactionService transactions;
    @Autowired private TransactionRepository repository;
    @Autowired private FxQuoteService quotes;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AccountsServiceClient accounts;
    @MockitoBean private AccountCurrencyClient currencies;
    @MockitoBean private FraudServiceClient fraud;
    @MockitoBean private PaymentComplianceService compliance;

    @BeforeEach
    void setUp() {
        when(currencies.currencyOf(eq(AUD_ACCOUNT), any())).thenReturn("AUD");
        when(currencies.currencyOf(eq(JPY_ACCOUNT), any())).thenReturn("JPY");
        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(FraudCheckResponse.newBuilder().setApproved(true).setRiskScore(0.0).setReason("OK").build());
    }

    private static long newUser() {
        return 2_000_000L + Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);
    }

    private static TransferRequest transfer(UUID quote) {
        var request = new TransferRequest(AUD_ACCOUNT, JPY_ACCOUNT, 100.00, "fx");
        request.setQuoteId(quote);
        return request;
    }

    private boolean consumed(UUID quote) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT consumed_at IS NOT NULL FROM transactions_service.fx_quotes WHERE id = ?", Boolean.class, quote));
    }

    @Test
    void ofManyConcurrentTransfersOnOneQuoteExactlyOneSettles() throws Exception {
        long user = newUser();
        var quote = quotes.quote(user, "AUD", "JPY");
        int threads = 8;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var outcomes = new ArrayList<java.util.concurrent.Future<String>>();
        for (int i = 0; i < threads; i++) {
            outcomes.add(pool.submit(() -> {
                start.await();
                try {
                    return transactions.transfer(transfer(quote.id()), user, null).getStatus().name();
                } catch (CodedProblemException refused) {
                    return refused.code();
                }
            }));
        }
        start.countDown();
        int completed = 0, used = 0;
        for (var outcome : outcomes) {
            String result = outcome.get();
            if ("COMPLETED".equals(result)) completed++;
            else if ("FX_QUOTE_ALREADY_USED".equals(result)) used++;
            else fail("unexpected outcome " + result);
        }
        pool.shutdown();

        assertEquals(1, completed);
        assertEquals(threads - 1, used);
        assertTrue(consumed(quote.id()));
        assertEquals(1, repository.findByUserIdOrderByCreatedAtDesc(user).size());
        // The losers were refused before the ledger was asked anything and their decisions finalized as ABORTED.
        assertEquals(threads - 1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM transactions_service.movement_decisions
                WHERE user_id = ? AND state = 'ABORTED' AND finalized""", Integer.class, user));
        // One decision committed, carrying the credit leg the ledger was given.
        var decision = jdbc.queryForMap("""
                SELECT state, finalized, fx_credit_amount, fx_credit_currency, fx_debit_currency, fx_quote_id
                FROM transactions_service.movement_decisions WHERE user_id = ? AND state = 'COMMITTED'""", user);
        assertEquals("COMMITTED", decision.get("state"));
        assertEquals(Boolean.TRUE, decision.get("finalized"));
        assertEquals(0, new BigDecimal("9800.00").compareTo((BigDecimal) decision.get("fx_credit_amount")));
        assertEquals("JPY", decision.get("fx_credit_currency"));
        assertEquals("AUD", decision.get("fx_debit_currency"));
        assertEquals(quote.id(), decision.get("fx_quote_id"));
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any(), any());
        verify(accounts, times(1)).applyMovement(any(), eq(Action.COMMIT), any(), any());
    }

    @Test
    void concurrentRetriesWithTheSameKeyAndQuoteAllGetTheSameTransactionAndOneLedgerMovement() throws Exception {
        long user = newUser();
        var quote = quotes.quote(user, "AUD", "JPY");
        int threads = 6;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var outcomes = new ArrayList<java.util.concurrent.Future<Long>>();
        for (int i = 0; i < threads; i++) {
            outcomes.add(pool.submit(() -> {
                var http = new org.springframework.mock.web.MockHttpServletRequest();
                http.addHeader("Idempotency-Key", "same-key-" + quote.id());
                start.await();
                return transactions.transfer(transfer(quote.id()), user, http).getId();
            }));
        }
        start.countDown();
        var ids = new java.util.HashSet<Long>();
        for (var outcome : outcomes) {
            ids.add(outcome.get());
        }
        pool.shutdown();

        assertEquals(1, ids.size(), "every retry replays the one transaction");
        assertEquals(1, repository.findByUserIdOrderByCreatedAtDesc(user).size());
        assertTrue(consumed(quote.id()));
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any(), any());
        verify(accounts, times(1)).applyMovement(any(), eq(Action.COMMIT), any(), any());
    }

    @Test
    void aDifferentKeyOnAUsedQuoteIsStillRefused() {
        long user = newUser();
        var quote = quotes.quote(user, "AUD", "JPY");
        var first = new org.springframework.mock.web.MockHttpServletRequest();
        first.addHeader("Idempotency-Key", "first-" + quote.id());
        transactions.transfer(transfer(quote.id()), user, first);

        var other = new org.springframework.mock.web.MockHttpServletRequest();
        other.addHeader("Idempotency-Key", "other-" + quote.id());
        assertEquals("FX_QUOTE_ALREADY_USED", assertThrows(CodedProblemException.class,
                () -> transactions.transfer(transfer(quote.id()), user, other)).code());
    }

    @Test
    void aFailedMovementRollsTheConsumptionBackSoTheQuoteCanBeRetried() {
        long user = newUser();
        var quote = quotes.quote(user, "AUD", "JPY");
        doThrow(io.grpc.Status.UNAVAILABLE.asRuntimeException()).doNothing().when(accounts)
                .applyMovement(any(), any(), any(), any());

        assertThrows(RuntimeException.class, () -> transactions.transfer(transfer(quote.id()), user, null));
        assertFalse(consumed(quote.id()), "a rolled-back reservation must not burn the quote");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM transactions_service.limit_events WHERE user_id = ?", Integer.class, user));

        assertEquals(TransactionStatus.COMPLETED, transactions.transfer(transfer(quote.id()), user, null).getStatus());
        assertTrue(consumed(quote.id()));
    }

    @Test
    void anotherCustomersQuoteIsNotFound() {
        var quote = quotes.quote(newUser(), "AUD", "JPY");
        var failure = assertThrows(CodedProblemException.class,
                () -> transactions.transfer(transfer(quote.id()), newUser(), null));
        assertEquals("FX_QUOTE_NOT_FOUND", failure.code());
        assertFalse(consumed(quote.id()));
    }

    @Test
    void theDecisionTableRefusesAHalfFilledCreditLeg() {
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO transactions_service.movement_decisions
                    (operation_id, user_id, from_account_id, to_account_id, amount, state, fx_rate)
                VALUES (?, 1, 2, 3, 10.00, 'STARTED', 1.5)""", UUID.randomUUID()));
    }
}
