package com.banking.transactionsservice.service;

import fraud.v1.Fraud.FraudCheckResponse;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.dto.*;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.repository.TransactionRepository;
import io.opentelemetry.api.metrics.DoubleHistogram;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TransactionServiceTest {

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private MovementCoordinator movementCoordinator;

    @Mock
    private FraudServiceClient fraudServiceClient;

    @Mock
    private PaymentComplianceService paymentComplianceService;

    @Mock
    private com.banking.transactionsservice.limits.LimitService limitService;

    @Mock
    private com.banking.transactionsservice.fx.FxQuoteService fxQuoteService;

    @Mock
    private TransferHoldService transferHoldService;

    @Mock
    private com.banking.transactionsservice.client.AccountsServiceClient accountsServiceClient;

    @Mock
    private com.banking.transactionsservice.client.AccountCurrencyClient accountCurrencyClient;

    @Mock
    private DoubleHistogram depositAmountHistogram;

    @Mock
    private DoubleHistogram withdrawAmountHistogram;

    @Mock
    private DoubleHistogram transferAmountHistogram;

    @InjectMocks
    private TransactionService transactionService;

    @Mock
    private HttpServletRequest httpServletRequest;

    private Transaction testTransaction;
    private Long testUserId = 1L;
    private Long testAccountId = 1L;

    @BeforeEach
    void setUp() {
        // Fraud service approves all transactions by default in unit tests
        when(fraudServiceClient.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(FraudCheckResponse.newBuilder().setApproved(true).setRiskScore(0.0).setReason("OK").build());

        testTransaction = new Transaction();
        testTransaction.setId(1L);
        testTransaction.setUserId(testUserId);
        testTransaction.setToAccountId(testAccountId);
        testTransaction.setAmount(100.00);
        testTransaction.setType(Transaction.TransactionType.DEPOSIT);
        testTransaction.setDescription("Test deposit");
        testTransaction.setStatus(Transaction.TransactionStatus.COMPLETED);
        testTransaction.setCreatedAt(LocalDateTime.now());
        testTransaction.setProcessedAt(LocalDateTime.now());
    }

    @Test
    void testGetUserTransactions() {
        // Arrange
        List<Transaction> transactions = Arrays.asList(testTransaction);
        when(transactionRepository.findByUserIdOrderByCreatedAtDesc(testUserId)).thenReturn(transactions);

        // Act
        List<TransactionResponse> result = transactionService.getUserTransactions(testUserId);

        // Assert
        assertNotNull(result);
        assertEquals(1, result.size());
        assertEquals(testTransaction.getId(), result.get(0).getId());
        assertEquals(testTransaction.getAmount().doubleValue(), result.get(0).getAmount());
        assertEquals(testTransaction.getType(), result.get(0).getType());
        assertNull(result.get(0).getCurrency());
        
        verify(transactionRepository, times(1)).findByUserIdOrderByCreatedAtDesc(testUserId);
        testTransaction.setSourceCurrency("AUD");
        assertEquals("AUD", transactionService.getUserTransactions(testUserId).get(0).getCurrency());
    }

    @Test
    void testDepositSuccess() {
        // Arrange
        DepositRequest request = new DepositRequest(testAccountId, 100.00, "Test deposit");
        when(accountCurrencyClient.currencyOf(testAccountId, httpServletRequest)).thenReturn("AUD");
        org.mockito.ArgumentCaptor<Transaction> posted = org.mockito.ArgumentCaptor.forClass(Transaction.class);
        when(movementCoordinator.execute(posted.capture())).thenReturn(testTransaction);

        // Act
        TransactionResponse result = transactionService.deposit(request, testUserId, httpServletRequest);

        // Assert
        assertNotNull(result);
        assertEquals(testTransaction.getId(), result.getId());
        assertEquals(testTransaction.getAmount().doubleValue(), result.getAmount());
        assertEquals(Transaction.TransactionType.DEPOSIT, result.getType());
        
        verify(movementCoordinator).execute(any(Transaction.class));
        assertEquals("AUD", posted.getValue().getSourceCurrency());
    }

    @Test
    void testDepositAccountNotOwned() {
        // Arrange
        DepositRequest request = new DepositRequest(testAccountId, 100.00, "Test deposit");

        when(movementCoordinator.execute(any())).thenThrow(new IllegalStateException("Unknown account"));

        // Act & Assert
        assertThrows(RuntimeException.class, () -> {
            transactionService.deposit(request, testUserId, httpServletRequest);
        });
    }

    @Test
    void replaysADepositWithTheSameIdempotencyKey() {
        DepositRequest request = new DepositRequest(testAccountId, 100.00, "Test deposit");
        Transaction existing = new Transaction(testUserId, null, testAccountId, 100.00,
                Transaction.TransactionType.DEPOSIT, "Test deposit");
        existing.setId(9L);
        existing.setStatus(Transaction.TransactionStatus.COMPLETED);
        existing.setIdempotencyHash(Idempotency.fingerprint(existing));
        when(httpServletRequest.getHeader("Idempotency-Key")).thenReturn("retry-1");
        when(transactionRepository.findByUserIdAndIdempotencyKey(testUserId, "retry-1")).thenReturn(java.util.Optional.of(existing));

        TransactionResponse result = transactionService.deposit(request, testUserId, httpServletRequest);

        assertEquals(9L, result.getId());
        verify(movementCoordinator, never()).execute(any());
    }

    @Test
    void spendingLabelsRowsWithoutASourceCurrencyWithTheirAccountCurrency() {
        when(limitService.limitCurrency()).thenReturn("AUD");
        when(accountCurrencyClient.currencyOf(eq(5L), any())).thenReturn("USD");
        when(accountCurrencyClient.currencyOf(eq(6L), any())).thenReturn("AUD");
        // Deposits and /api/v1/movements rows carry no source currency; account 5 is a USD account.
        var rows = List.of(
                aggregate(Transaction.TransactionCategory.INCOME, null, Transaction.TransactionType.DEPOSIT, null, 5L, "80.00"),
                aggregate(Transaction.TransactionCategory.INCOME, null, Transaction.TransactionType.DEPOSIT, null, 6L, "20.00"),
                aggregate(Transaction.TransactionCategory.GROCERIES, null, Transaction.TransactionType.WITHDRAWAL, 5L, null, "4.00"),
                aggregate(Transaction.TransactionCategory.GROCERIES, "AUD", Transaction.TransactionType.WITHDRAWAL, 6L, null, "10.00"));
        when(transactionRepository.spending(eq(testUserId), isNull(), any(), any())).thenReturn(rows);

        var report = transactionService.spending(testUserId, null, null, null, httpServletRequest);

        assertEquals(2, report.income().size());
        assertEquals("AUD", report.income().get(0).currency());
        assertEquals("20.00", report.income().get(0).total());
        assertEquals("USD", report.income().get(1).currency());
        assertEquals("80.00", report.income().get(1).total());
        assertEquals(2, report.spending().size());
        assertEquals("AUD", report.spending().get(0).currency());
        assertEquals("10.00", report.spending().get(0).total());
        assertEquals("USD", report.spending().get(1).currency());
        assertEquals("4.00", report.spending().get(1).total());
    }

    private static TransactionRepository.CategoryAggregate aggregate(Transaction.TransactionCategory category,
            String currency, Transaction.TransactionType type, Long from, Long to, String amount) {
        var row = mock(TransactionRepository.CategoryAggregate.class);
        when(row.getCategory()).thenReturn(category);
        when(row.getSourceCurrency()).thenReturn(currency);
        when(row.getType()).thenReturn(type);
        when(row.getFromAccountId()).thenReturn(from);
        when(row.getToAccountId()).thenReturn(to);
        when(row.getTotal()).thenReturn(1L);
        when(row.getAmount()).thenReturn(new java.math.BigDecimal(amount));
        return row;
    }

    @Test
    void transfersUseAFixedMerchantCategory() {
        org.springframework.test.util.ReflectionTestUtils.setField(transactionService, "transferMerchantCategory", "4829");
        for (int i = 0; i < 20; i++) {
            assertEquals("4829", transactionService.merchantCategory("TRANSFER"));
        }
        assertEquals("6011", transactionService.merchantCategory("DEPOSIT"));
        assertEquals("6011", transactionService.merchantCategory("WITHDRAWAL"));
        org.springframework.test.util.ReflectionTestUtils.setField(transactionService, "transferMerchantCategory", "");
        assertEquals("4829", transactionService.merchantCategory("TRANSFER"));
    }

    @Test
    void customerMovementsGetTheSameFourDigitMerchantCategory() {
        // CustomerMovements calls the static form with the movement type's name.
        assertEquals("6011", TransactionService.merchantCategory("DEPOSIT", "4829"));
        assertEquals("6011", TransactionService.merchantCategory("WITHDRAWAL", "4829"));
        assertEquals("4829", TransactionService.merchantCategory("TRANSFER", null));
        assertEquals("4816", TransactionService.merchantCategory("TRANSFER", "4816"));
    }

    @Test
    void aMissingIdempotencyKeyIsRefusedWhenRequired() {
        org.springframework.test.util.ReflectionTestUtils.setField(transactionService, "requireIdempotencyKey", true);
        DepositRequest request = new DepositRequest(testAccountId, 100.00, "Test deposit");

        var refused = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> transactionService.deposit(request, testUserId, httpServletRequest));

        assertEquals(400, refused.getStatusCode().value());
        verify(movementCoordinator, never()).execute(any());
        verifyNoInteractions(fraudServiceClient);
    }

    @Test
    void rejectsAReusedIdempotencyKeyForADifferentDeposit() {
        DepositRequest request = new DepositRequest(testAccountId, 100.00, "Test deposit");
        Transaction existing = new Transaction(testUserId, null, testAccountId, 50.00,
                Transaction.TransactionType.DEPOSIT, "Test deposit");
        existing.setId(9L);
        existing.setIdempotencyHash(Idempotency.fingerprint(existing));
        when(httpServletRequest.getHeader("Idempotency-Key")).thenReturn("retry-1");
        when(transactionRepository.findByUserIdAndIdempotencyKey(testUserId, "retry-1")).thenReturn(java.util.Optional.of(existing));

        var conflict = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> transactionService.deposit(request, testUserId, httpServletRequest));
        assertEquals(409, conflict.getStatusCode().value());
    }

    @Test
    void testWithdrawSuccess() {
        // Arrange
        WithdrawRequest request = new WithdrawRequest(testAccountId, 100.00, "Test withdrawal");
        
        Transaction withdrawalTransaction = new Transaction();
        withdrawalTransaction.setId(2L);
        withdrawalTransaction.setUserId(testUserId);
        withdrawalTransaction.setFromAccountId(testAccountId);
        withdrawalTransaction.setAmount(100.00);
        withdrawalTransaction.setType(Transaction.TransactionType.WITHDRAWAL);
        withdrawalTransaction.setStatus(Transaction.TransactionStatus.COMPLETED);
        withdrawalTransaction.setCreatedAt(LocalDateTime.now());
        withdrawalTransaction.setProcessedAt(LocalDateTime.now());
        
        when(movementCoordinator.execute(any(Transaction.class))).thenReturn(withdrawalTransaction);

        // Act
        TransactionResponse result = transactionService.withdraw(request, testUserId, httpServletRequest);

        // Assert
        assertNotNull(result);
        assertEquals(withdrawalTransaction.getId(), result.getId());
        assertEquals(withdrawalTransaction.getAmount().doubleValue(), result.getAmount());
        assertEquals(Transaction.TransactionType.WITHDRAWAL, result.getType());
        
        verify(movementCoordinator).execute(any(Transaction.class));
    }

    @Test
    void testWithdrawInsufficientBalance() {
        // Arrange
        WithdrawRequest request = new WithdrawRequest(testAccountId, 600.00, "Test withdrawal");

        when(movementCoordinator.execute(any())).thenThrow(new InsufficientFundsException("Insufficient funds"));

        // Act & Assert
        assertThrows(RuntimeException.class, () -> {
            transactionService.withdraw(request, testUserId, httpServletRequest);
        });
        
    }

    @Test
    void testTransferSuccess() {
        // Arrange
        Long fromAccountId = 1L;
        Long toAccountId = 2L;
        TransferRequest request = new TransferRequest(fromAccountId, toAccountId, 100.00, "Test transfer");
        
        
        Transaction transferTransaction = new Transaction();
        transferTransaction.setId(3L);
        transferTransaction.setUserId(testUserId);
        transferTransaction.setFromAccountId(fromAccountId);
        transferTransaction.setToAccountId(toAccountId);
        transferTransaction.setAmount(100.00);
        transferTransaction.setType(Transaction.TransactionType.TRANSFER);
        transferTransaction.setStatus(Transaction.TransactionStatus.COMPLETED);
        transferTransaction.setCreatedAt(LocalDateTime.now());
        transferTransaction.setProcessedAt(LocalDateTime.now());
        
        when(movementCoordinator.execute(any(Transaction.class))).thenReturn(transferTransaction);

        // Act
        TransactionResponse result = transactionService.transfer(request, testUserId, httpServletRequest);

        // Assert
        assertNotNull(result);
        assertEquals(transferTransaction.getId(), result.getId());
        assertEquals(transferTransaction.getAmount().doubleValue(), result.getAmount());
        assertEquals(Transaction.TransactionType.TRANSFER, result.getType());
        
        verify(paymentComplianceService, times(1)).verifyTransferCompliance(fromAccountId, toAccountId);
        verify(movementCoordinator).execute(any(Transaction.class));
    }

    @Test
    void testTransferInsufficientBalance() {
        // Arrange
        Long fromAccountId = 1L;
        Long toAccountId = 2L;
        TransferRequest request = new TransferRequest(fromAccountId, toAccountId, 600.00, "Test transfer");
        

        when(movementCoordinator.execute(any())).thenThrow(new InsufficientFundsException("Insufficient funds"));

        // Act & Assert
        assertThrows(RuntimeException.class, () -> {
            transactionService.transfer(request, testUserId, httpServletRequest);
        });
        
    }

    @Test
    void testTransferComplianceReview() {
        // Arrange
        Long fromAccountId = 1L;
        Long toAccountId = 2L;
        TransferRequest request = new TransferRequest(fromAccountId, toAccountId, 100.00, "Test transfer");

        doThrow(new RuntimeException("Compliance screening requires review"))
                .when(paymentComplianceService).verifyTransferCompliance(fromAccountId, toAccountId);

        // Act & Assert
        RuntimeException exception = assertThrows(RuntimeException.class, () -> {
            transactionService.transfer(request, testUserId, httpServletRequest);
        });
        assertTrue(exception.getMessage().contains("Compliance screening requires review"));

        verify(paymentComplianceService, times(1)).verifyTransferCompliance(fromAccountId, toAccountId);
        verify(movementCoordinator, never()).execute(any(Transaction.class));
    }

    @Test
    void testDepositDoesNotBlockUnrelatedAccountDuringSlowFraudCheck() throws Exception {
        Long slowAccountId = 1L;
        Long fastAccountId = 2L;
        CountDownLatch slowFraudStarted = new CountDownLatch(1);
        CountDownLatch releaseSlowFraud = new CountDownLatch(1);
        AtomicLong transactionIds = new AtomicLong(1L);

        when(fraudServiceClient.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    if (String.valueOf(slowAccountId).equals(invocation.getArgument(0))) {
                        slowFraudStarted.countDown();
                        assertTrue(releaseSlowFraud.await(2, TimeUnit.SECONDS));
                    }
                    return FraudCheckResponse.newBuilder()
                            .setApproved(true)
                            .setRiskScore(0.0)
                            .setReason("OK")
                            .build();
                });
        when(movementCoordinator.execute(any(Transaction.class))).thenAnswer(invocation -> {
            Transaction transaction = invocation.getArgument(0);
            transaction.setId(transactionIds.getAndIncrement());
            return transaction;
        });

        ExecutorService executorService = Executors.newFixedThreadPool(2);
        try {
            Future<TransactionResponse> slowDeposit = executorService.submit(() ->
                    transactionService.deposit(
                            new DepositRequest(slowAccountId, 100.00, "Slow fraud check"),
                            testUserId,
                            httpServletRequest));

            assertTrue(slowFraudStarted.await(1, TimeUnit.SECONDS));

            Future<TransactionResponse> fastDeposit = executorService.submit(() ->
                    transactionService.deposit(
                            new DepositRequest(fastAccountId, 50.00, "Fast unrelated deposit"),
                            testUserId,
                            httpServletRequest));

            assertNotNull(fastDeposit.get(500, TimeUnit.MILLISECONDS));
            releaseSlowFraud.countDown();
            assertNotNull(slowDeposit.get(1, TimeUnit.SECONDS));
        } finally {
            releaseSlowFraud.countDown();
            executorService.shutdownNow();
        }
    }
}
