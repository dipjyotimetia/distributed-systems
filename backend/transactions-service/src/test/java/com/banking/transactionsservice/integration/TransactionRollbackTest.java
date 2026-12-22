package com.banking.transactionsservice.integration;

import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.dto.TransferRequest;
import com.banking.transactionsservice.dto.WithdrawRequest;
import com.banking.transactionsservice.dto.TransactionQuery;
import com.banking.transactionsservice.dto.TransactionResponse;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.repository.TransactionRepository;
import com.banking.transactionsservice.service.PaymentComplianceService;
import com.banking.transactionsservice.service.TransactionService;
import com.banking.transactionsservice.service.MovementCoordinator.Action;
import org.springframework.jdbc.core.JdbcTemplate;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.data.domain.Page;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import fraud.v1.Fraud.FraudCheckResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(SpringExtension.class)
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class TransactionRollbackTest {

    @Autowired
    private TransactionService transactionService;

    @Autowired
    private TransactionRepository transactionRepository;

    @MockitoBean
    private AccountsServiceClient accountsServiceClient;

    @MockitoBean
    private FraudServiceClient fraudServiceClient;

    @MockitoBean
    private PaymentComplianceService paymentComplianceService;

    @MockitoBean
    private com.banking.transactionsservice.client.AccountCurrencyClient accountCurrencyClient;

    @MockitoBean
    private HttpServletRequest httpServletRequest;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void cancellationIsOwnedConditionalAndIdempotent() {
        Transaction pending = new Transaction(501L, 11L, 12L, 25.00,
                Transaction.TransactionType.TRANSFER, "Seeded pending");
        Long pendingId = transactionRepository.saveAndFlush(pending).getId();

        assertEquals(Transaction.TransactionStatus.PENDING,
                transactionService.getTransaction(pendingId, 501L).getStatus());
        var notFound = assertThrows(ResponseStatusException.class,
                () -> transactionService.cancelTransaction(pendingId, 502L));
        assertEquals(404, notFound.getStatusCode().value());
        assertEquals(Transaction.TransactionStatus.PENDING,
                transactionService.getTransaction(pendingId, 501L).getStatus());

        var cancelled = transactionService.cancelTransaction(pendingId, 501L);
        assertEquals(Transaction.TransactionStatus.CANCELLED, cancelled.getStatus());
        assertNotNull(cancelled.getProcessedAt());
        assertEquals(cancelled.getProcessedAt(),
                transactionService.cancelTransaction(pendingId, 501L).getProcessedAt());

        Transaction settled = new Transaction(501L, 11L, 12L, 25.00,
                Transaction.TransactionType.TRANSFER, "Seeded completed");
        settled.setStatus(Transaction.TransactionStatus.COMPLETED);
        Long settledId = transactionRepository.saveAndFlush(settled).getId();
        var conflict = assertThrows(ResponseStatusException.class,
                () -> transactionService.cancelTransaction(settledId, 501L));
        assertEquals(409, conflict.getStatusCode().value());
        assertEquals(Transaction.TransactionStatus.COMPLETED,
                transactionService.getTransaction(settledId, 501L).getStatus());
    }

    @Test
    void queryFiltersAndSummaryAreScopedToTheOwnerAndAccount() {
        long userId = 501L;
        long accountId = 11L;
        var first = new Transaction(userId, accountId, 12L, 25.00,
                Transaction.TransactionType.TRANSFER, "Synthetic rent");
        var second = new Transaction(userId, 12L, accountId, 25.00,
                Transaction.TransactionType.TRANSFER, "Synthetic rent");
        var unrelated = new Transaction(userId, 13L, 14L, 25.00,
                Transaction.TransactionType.TRANSFER, "Synthetic rent");
        var otherUser = new Transaction(502L, accountId, 12L, 25.00,
                Transaction.TransactionType.TRANSFER, "Synthetic rent");
        transactionRepository.saveAllAndFlush(List.of(first, second, unrelated, otherUser));
        when(accountsServiceClient.validateAccountOwnership(eq(accountId), any(HttpServletRequest.class))).thenReturn(true);
        var request = mock(HttpServletRequest.class);
        var filters = new TransactionQuery(accountId, Transaction.TransactionType.TRANSFER,
                Transaction.TransactionStatus.PENDING, null, null, 25.0, 25.0,
                null, "SYNTHETIC", 0, 1, "amount,asc", null);

        var page = (Page<?>) transactionService.queryTransactions(userId, filters, true, request);
        assertEquals(2, page.getTotalElements());
        assertEquals(first.getId(), ((TransactionResponse) page.getContent().get(0)).getId());
        assertEquals(2, transactionService.summarize(userId, accountId, request).totalTransactions());
        assertEquals(3, transactionService.summarize(userId, null, request).pendingTransactions());
        assertEquals(unrelated.getId(), transactionService.recentTransactions(userId, 1).get(0).getId());
    }

    @BeforeEach
    void setUp() {
        when(accountCurrencyClient.currencyOf(anyLong(), any())).thenReturn("AUD");
        jdbc.update("DELETE FROM transactions_service.event_outbox");
        jdbc.update("DELETE FROM transactions_service.movement_decisions");
        jdbc.update("DELETE FROM transactions_service.scheduled_payment_runs");
        transactionRepository.deleteAll();
        // Fraud service approves all transactions by default in tests
        when(fraudServiceClient.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(FraudCheckResponse.newBuilder().setApproved(true).setRiskScore(0.0).setReason("OK").build());
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void compensatesAfterLedgerFailureAndAllowsRetry() {
        long owner = 901L;
        assertThrows(RuntimeException.class, () -> transactionService.transfer(
                new TransferRequest(11L, 12L, 25.00, "x".repeat(501)), owner, httpServletRequest));

        var calls = inOrder(accountsServiceClient);
        calls.verify(accountsServiceClient).applyMovement(any(), eq(Action.RESERVE), any());
        calls.verify(accountsServiceClient).applyMovement(any(), eq(Action.COMPENSATE), any());
        assertTrue(transactionRepository.findByUserIdOrderByCreatedAtDesc(owner).isEmpty());

        var result = transactionService.transfer(new TransferRequest(11L, 12L, 25.00, "Retry"), owner, httpServletRequest);
        assertEquals(Transaction.TransactionStatus.COMPLETED, result.getStatus());
        calls.verify(accountsServiceClient).applyMovement(any(), eq(Action.RESERVE), any());
        calls.verify(accountsServiceClient).applyMovement(any(), eq(Action.COMMIT), any());
        assertEquals(1, transactionRepository.findByUserIdOrderByCreatedAtDesc(owner).size());
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void retryReconcilesCommittedDecisionAfterAmbiguousAccountResponse() {
        long owner = 902L;
        doThrow(new IllegalStateException("response lost")).doNothing()
                .when(accountsServiceClient).applyMovement(any(), eq(Action.COMMIT), any());

        var ambiguous = assertThrows(ResponseStatusException.class, () -> transactionService.transfer(
                new TransferRequest(21L, 22L, 15.00, "First"), owner, httpServletRequest));
        assertEquals(503, ambiguous.getStatusCode().value());
        assertEquals(1, transactionRepository.findByUserIdOrderByCreatedAtDesc(owner).size());

        // The next distinct movement resolves the first operation with its original ID.
        var first = org.mockito.ArgumentCaptor.forClass(java.util.UUID.class);
        verify(accountsServiceClient).applyMovement(first.capture(), eq(Action.COMMIT), any());
        transactionService.transfer(new TransferRequest(21L, 22L, 20.00, "Second"), owner, httpServletRequest);
        verify(accountsServiceClient, times(2)).applyMovement(eq(first.getValue()), eq(Action.COMMIT), any());
        assertEquals(2, transactionRepository.findByUserIdOrderByCreatedAtDesc(owner).size());
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void withdrawalStoresTheCallerMerchantCategoryAndScreensFraudWithIt() {
        var request = new WithdrawRequest(31L, 18.40, "market");
        request.setMerchantCategoryCode("5411");
        request.setCounterpartyName("Market");
        var result = transactionService.withdraw(request, 903L, httpServletRequest);
        assertEquals(Transaction.TransactionCategory.GROCERIES, result.getCategory());
        assertEquals(Transaction.CategorySource.SYSTEM, result.getCategorySource());
        assertEquals("5411", result.getMerchantCategoryCode());
        assertEquals("Market", result.getCounterpartyName());
        verify(fraudServiceClient).checkTransaction(eq("31"), eq("903"), anyDouble(), eq("WITHDRAWAL"), eq("5411"));
    }

    @Test
    void spendingExcludesUnsettledRowsAndRecategoriseDoesNotMoveMoney() {
        long user = 777L;
        var groceries = new Transaction(user, 1L, null, 12.50, Transaction.TransactionType.WITHDRAWAL, "market");
        groceries.setStatus(Transaction.TransactionStatus.COMPLETED);
        groceries.setCategory(Transaction.TransactionCategory.GROCERIES);
        groceries.setSourceCurrency("AUD");
        var income = new Transaction(user, null, 1L, 100.00, Transaction.TransactionType.DEPOSIT, "pay");
        income.setStatus(Transaction.TransactionStatus.COMPLETED);
        income.setCategory(Transaction.TransactionCategory.INCOME);
        var transfer = new Transaction(user, 1L, 2L, 40.00, Transaction.TransactionType.TRANSFER, "save");
        transfer.setStatus(Transaction.TransactionStatus.COMPLETED);
        transfer.setCategory(Transaction.TransactionCategory.TRANSFER);
        var pending = new Transaction(user, 1L, null, 9.00, Transaction.TransactionType.WITHDRAWAL, "later");
        pending.setCategory(Transaction.TransactionCategory.DINING);
        transactionRepository.saveAllAndFlush(List.of(groceries, income, transfer, pending));

        var report = transactionService.spending(user, null, null, null, mock(HttpServletRequest.class));
        assertEquals(1, report.spending().size());
        assertEquals("GROCERIES", report.spending().get(0).category());
        assertEquals("12.50", report.spending().get(0).total());
        assertEquals("AUD", report.spending().get(0).currency());
        assertEquals("100.00", report.income().get(0).total());
        assertEquals("TRANSFER", report.internalTransfers().get(0).category());
        assertEquals("40.00", report.internalTransfers().get(0).total());

        var updated = transactionService.recategorize(groceries.getId(), user, "DINING");
        assertEquals(Transaction.TransactionCategory.DINING, updated.getCategory());
        assertEquals(Transaction.CategorySource.CUSTOMER, updated.getCategorySource());
        assertEquals(12.50, updated.getAmount());
        var foreign = assertThrows(ResponseStatusException.class,
                () -> transactionService.recategorize(groceries.getId(), user + 1, "DINING"));
        assertEquals(404, foreign.getStatusCode().value());
    }
}
