package com.banking.transactionsservice.controller;

import com.banking.transactionsservice.contract.ContractJson;
import com.banking.transactionsservice.dto.*;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.security.UserAuthenticationDetails;
import com.banking.transactionsservice.service.InsufficientFundsException;
import com.banking.transactionsservice.service.TransactionService;
import tools.jackson.databind.json.JsonMapper;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongCounterBuilder;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@WebMvcTest(value = TransactionController.class, excludeAutoConfiguration = {
    org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration.class,
    org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration.class
})
@ContextConfiguration(classes = {TransactionController.class, com.banking.transactionsservice.advice.GlobalExceptionHandler.class,
        TransactionControllerTest.TestConfig.class})
@WithMockUser(username="testuser")
class TransactionControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TransactionService transactionService;

    @Autowired
    private JsonMapper objectMapper;

    private TransactionResponse testTransactionResponse;
    private DepositRequest depositRequest;
    private WithdrawRequest withdrawRequest;
    private TransferRequest transferRequest;
    private Long testUserId = 1L;
    private Long testAccountId = 1L;

    @BeforeEach
    void setUp() {
        testTransactionResponse = new TransactionResponse();
        testTransactionResponse.setId(1L);
        testTransactionResponse.setUserId(testUserId);
        testTransactionResponse.setToAccountId(testAccountId);
        testTransactionResponse.setAmount(100.00);
        testTransactionResponse.setType(Transaction.TransactionType.DEPOSIT);
        testTransactionResponse.setDescription("Test deposit");
        testTransactionResponse.setStatus(Transaction.TransactionStatus.COMPLETED);
        testTransactionResponse.setCreatedAt(LocalDateTime.now());
        testTransactionResponse.setProcessedAt(LocalDateTime.now());

        depositRequest = new DepositRequest(testAccountId, 100.00, "Test deposit");
        withdrawRequest = new WithdrawRequest(testAccountId, 50.00, "Test withdrawal");
        transferRequest = new TransferRequest(testAccountId, 2L, 75.00, "Test transfer");
        
        // Manually set up the SecurityContext
        HttpServletRequest mockRequest = mock(HttpServletRequest.class);
        UserAuthenticationDetails userDetails = new UserAuthenticationDetails(mockRequest, testUserId);
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                "testuser", null, Collections.emptyList());
        authentication.setDetails(userDetails);
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    @Test
    void getUserTransactions_Success() throws Exception {
        // Arrange
        List<TransactionResponse> transactions = Arrays.asList(testTransactionResponse);
        when(transactionService.getUserTransactions(testUserId)).thenReturn(transactions);

        // Act & Assert
        mockMvc.perform(get("/api/v1/transactions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(1L))
                .andExpect(jsonPath("$[0].amount").value(100.00))
                .andExpect(jsonPath("$[0].type").value("DEPOSIT"))
                .andExpect(jsonPath("$[0].description").value("Test deposit"));

        verify(transactionService, times(1)).getUserTransactions(testUserId);
    }

    @Test
    void filteredListBindsAccountAndPage() throws Exception {
        var query = new TransactionQuery(testAccountId, null, Transaction.TransactionStatus.COMPLETED,
                null, null, null, null, null, null, 0, 2, "id,asc", null);
        when(transactionService.queryTransactions(eq(testUserId), eq(query), eq(false), any(HttpServletRequest.class)))
                .thenReturn(new PageImpl<>(List.of(testTransactionResponse), PageRequest.of(0, 2, Sort.by("id")), 1));

        mockMvc.perform(get("/api/v1/transactions").param("accountId", testAccountId.toString())
                .param("status", "COMPLETED").param("page", "0").param("size", "2").param("sort", "id,asc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(1))
                .andExpect(jsonPath("$.pageable.pageSize").value(2))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.sort.sorted").value(true));
    }

    @Test
    void detailAndCancellationReturnScopedOutcomes() throws Exception {
        when(transactionService.getTransaction(1L, testUserId)).thenReturn(testTransactionResponse);
        when(transactionService.cancelTransaction(1L, testUserId))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT));

        mockMvc.perform(get("/api/v1/transactions/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1));
        mockMvc.perform(patch("/api/v1/transactions/1/cancel"))
                .andExpect(status().isConflict());
    }

    @Test
    void deposit_Success() throws Exception {
        // Arrange
        when(transactionService.deposit(any(DepositRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenReturn(testTransactionResponse);

        // Act & Assert
        mockMvc.perform(post("/api/v1/transactions/deposit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(depositRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(1L))
                .andExpect(jsonPath("$.amount").value(100.00))
                .andExpect(jsonPath("$.type").value("DEPOSIT"))
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        verify(transactionService, times(1)).deposit(any(DepositRequest.class), eq(testUserId), any(HttpServletRequest.class));
    }

    @Test
    void deposit_InvalidInput() throws Exception {
        // Arrange
        depositRequest.setAmount(-10.00); // Invalid negative amount

        // Act & Assert
        mockMvc.perform(post("/api/v1/transactions/deposit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(depositRequest)))
                .andExpect(status().isBadRequest());

        verify(transactionService, never()).deposit(any(DepositRequest.class), anyLong(), any(HttpServletRequest.class));
    }

    @Test
    void deposit_AccountNotOwned() throws Exception {
        // Arrange
        when(transactionService.deposit(any(DepositRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenThrow(new RuntimeException("Account not owned by user"));

        // Act & Assert
        mockMvc.perform(post("/api/v1/transactions/deposit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(depositRequest)))
                .andExpect(status().isBadRequest());

        verify(transactionService, times(1)).deposit(any(DepositRequest.class), eq(testUserId), any(HttpServletRequest.class));
    }

    @Test
    void deposit_InsufficientBalance() throws Exception {
        when(transactionService.deposit(any(DepositRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenThrow(new InsufficientFundsException("Insufficient balance"));

        mockMvc.perform(post("/api/v1/transactions/deposit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(depositRequest)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"))
                .andExpect(jsonPath("$.message").value("Insufficient balance"));

        verify(transactionService, times(1)).deposit(any(DepositRequest.class), eq(testUserId), any(HttpServletRequest.class));
    }

    @Test
    void deposit_NullPointerException() throws Exception {
        when(transactionService.deposit(any(DepositRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenThrow(new NullPointerException());

        mockMvc.perform(post("/api/v1/transactions/deposit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(depositRequest)))
                .andExpect(status().isInternalServerError());

        verify(transactionService, times(1)).deposit(any(DepositRequest.class), eq(testUserId), any(HttpServletRequest.class));
    }

    @Test
    void withdraw_Success() throws Exception {
        // Arrange
        TransactionResponse withdrawResponse = new TransactionResponse();
        withdrawResponse.setId(2L);
        withdrawResponse.setUserId(testUserId);
        withdrawResponse.setFromAccountId(testAccountId);
        withdrawResponse.setAmount(50.00);
        withdrawResponse.setType(Transaction.TransactionType.WITHDRAWAL);
        withdrawResponse.setDescription("Test withdrawal");
        withdrawResponse.setStatus(Transaction.TransactionStatus.COMPLETED);
        withdrawResponse.setCreatedAt(LocalDateTime.now());
        withdrawResponse.setProcessedAt(LocalDateTime.now());

        when(transactionService.withdraw(any(WithdrawRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenReturn(withdrawResponse);

        // Act & Assert
        mockMvc.perform(post("/api/v1/transactions/withdraw")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(withdrawRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(2L))
                .andExpect(jsonPath("$.amount").value(50.00))
                .andExpect(jsonPath("$.type").value("WITHDRAWAL"))
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        verify(transactionService, times(1)).withdraw(any(WithdrawRequest.class), eq(testUserId), any(HttpServletRequest.class));
    }

    @Test
    void withdraw_InsufficientBalance() throws Exception {
        // Arrange
        when(transactionService.withdraw(any(WithdrawRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenThrow(new InsufficientFundsException("Insufficient balance"));

        // Act & Assert
        mockMvc.perform(post("/api/v1/transactions/withdraw")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(withdrawRequest)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));

        verify(transactionService, times(1)).withdraw(any(WithdrawRequest.class), eq(testUserId), any(HttpServletRequest.class));
    }

    @Test
    void transfer_Success() throws Exception {
        // Arrange
        TransactionResponse transferResponse = new TransactionResponse();
        transferResponse.setId(3L);
        transferResponse.setUserId(testUserId);
        transferResponse.setFromAccountId(testAccountId);
        transferResponse.setToAccountId(2L);
        transferResponse.setAmount(75.00);
        transferResponse.setType(Transaction.TransactionType.TRANSFER);
        transferResponse.setDescription("Test transfer");
        transferResponse.setStatus(Transaction.TransactionStatus.COMPLETED);
        transferResponse.setCreatedAt(LocalDateTime.now());
        transferResponse.setProcessedAt(LocalDateTime.now());

        when(transactionService.transfer(any(TransferRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenReturn(transferResponse);

        // Act & Assert
        mockMvc.perform(post("/api/v1/transactions/transfer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(transferRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(3L))
                .andExpect(jsonPath("$.amount").value(75.00))
                .andExpect(jsonPath("$.type").value("TRANSFER"))
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        verify(transactionService, times(1)).transfer(any(TransferRequest.class), eq(testUserId), any(HttpServletRequest.class));
    }

    @Test
    void transfer_SameAccount() throws Exception {
        // Arrange
        transferRequest.setToAccountId(testAccountId); // Same as fromAccountId

        // Act & Assert
        mockMvc.perform(post("/api/v1/transactions/transfer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(transferRequest)))
                .andExpect(status().isBadRequest());

        verify(transactionService, never()).transfer(any(TransferRequest.class), anyLong(), any(HttpServletRequest.class));
    }

    @Test
    void transfer_InsufficientBalance() throws Exception {
        // Arrange
        when(transactionService.transfer(any(TransferRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenThrow(new InsufficientFundsException("Insufficient balance"));

        // Act & Assert
        mockMvc.perform(post("/api/v1/transactions/transfer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(transferRequest)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));

        verify(transactionService, times(1)).transfer(any(TransferRequest.class), eq(testUserId), any(HttpServletRequest.class));
    }

    @Test
    void transfer_LimitExceededIsProblemJsonWithStableCodeAndLimitName() throws Exception {
        var violation = new com.banking.transactionsservice.limits.LimitPolicy.Violation(
                com.banking.transactionsservice.limits.LimitType.DAILY, new java.math.BigDecimal("50000.00"),
                new java.math.BigDecimal("49000.00"), new java.math.BigDecimal("2000.00"));
        when(transactionService.transfer(any(TransferRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenThrow(new com.banking.transactionsservice.limits.LimitExceededException(violation, "AUD"));

        mockMvc.perform(post("/api/v1/transactions/transfer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(transferRequest)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.limit").value("DAILY"))
                .andExpect(jsonPath("$.limitValue").value("50000.00"))
                .andExpect(jsonPath("$.used").value("49000.00"))
                .andExpect(jsonPath("$.currency").value("AUD"));
    }

    @Test
    void transfer_PassesTheFxQuoteIdToTheService() throws Exception {
        var quoteId = java.util.UUID.randomUUID();
        when(transactionService.transfer(any(TransferRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenThrow(new com.banking.transactionsservice.service.CrossCurrencyUnsupportedException());
        transferRequest.setQuoteId(quoteId);

        mockMvc.perform(post("/api/v1/transactions/transfer")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(transferRequest)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("CROSS_CURRENCY_UNSUPPORTED"));

        var captured = org.mockito.ArgumentCaptor.forClass(TransferRequest.class);
        verify(transactionService).transfer(captured.capture(), eq(testUserId), any(HttpServletRequest.class));
        org.junit.jupiter.api.Assertions.assertEquals(quoteId, captured.getValue().getQuoteId());
    }

    @TestConfiguration
    static class TestConfig {
        
        @Bean
        public ContractJson contractJson() {
            return new ContractJson();
        }

        @Bean
        public Validator validator() {
            return Validation.buildDefaultValidatorFactory().getValidator();
        }

        @Bean
        @Primary
        public Tracer tracer() {
            Tracer mockTracer = mock(Tracer.class);
            SpanBuilder mockSpanBuilder = mock(SpanBuilder.class);
            Span mockSpan = mock(Span.class);
            
            lenient().when(mockTracer.spanBuilder(anyString())).thenReturn(mockSpanBuilder);
            lenient().when(mockSpanBuilder.startSpan()).thenReturn(mockSpan);
            lenient().when(mockSpan.setAttribute(anyString(), anyString())).thenReturn(mockSpan);
            lenient().when(mockSpan.setAttribute(anyString(), any(Long.class))).thenReturn(mockSpan);
            lenient().when(mockSpan.setAttribute(anyString(), any(Boolean.class))).thenReturn(mockSpan);
            
            return mockTracer;
        }
        
        @Bean
        @Primary
        public Meter meter() {
            Meter mockMeter = mock(Meter.class);
            LongCounterBuilder mockBuilder = mock(LongCounterBuilder.class);
            LongCounter mockCounter = mock(LongCounter.class);
            
            lenient().when(mockMeter.counterBuilder(anyString())).thenReturn(mockBuilder);
            lenient().when(mockBuilder.setDescription(anyString())).thenReturn(mockBuilder);
            lenient().when(mockBuilder.setUnit(anyString())).thenReturn(mockBuilder);
            lenient().when(mockBuilder.build()).thenReturn(mockCounter);
            
            return mockMeter;
        }
    }

    static Stream<RuntimeException> databaseFailures() {
        return Stream.of(new CannotCreateTransactionException("no connection"),
                new DataAccessResourceFailureException("connection closed"), new QueryTimeoutException("too slow"));
    }

    @ParameterizedTest
    @MethodSource("databaseFailures")
    void anUnavailableDatabaseIsNotReportedAsABadRequest(RuntimeException failure) throws Exception {
        when(transactionService.deposit(any(DepositRequest.class), anyLong(), any(HttpServletRequest.class))).thenThrow(failure);
        when(transactionService.withdraw(any(WithdrawRequest.class), anyLong(), any(HttpServletRequest.class))).thenThrow(failure);
        when(transactionService.transfer(any(TransferRequest.class), anyLong(), any(HttpServletRequest.class))).thenThrow(failure);

        for (var movement : java.util.Map.of("deposit", depositRequest, "withdraw", withdrawRequest,
                "transfer", transferRequest).entrySet()) {
            mockMvc.perform(post("/api/v1/transactions/" + movement.getKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(movement.getValue())))
                    .andExpect(status().isInternalServerError());
        }
    }

    @Test
    void aConstraintViolationIsStillABadRequest() throws Exception {
        when(transactionService.transfer(any(TransferRequest.class), anyLong(), any(HttpServletRequest.class)))
                .thenThrow(new DataIntegrityViolationException("constraint"));

        mockMvc.perform(post("/api/v1/transactions/transfer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(transferRequest)))
                .andExpect(status().isBadRequest());
    }
}
