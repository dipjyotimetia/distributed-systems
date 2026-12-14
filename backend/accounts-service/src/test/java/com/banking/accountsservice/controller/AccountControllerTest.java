package com.banking.accountsservice.controller;

import com.banking.accountsservice.contract.ContractJson;
import com.banking.accountsservice.dto.AccountCreateRequest;
import com.banking.accountsservice.dto.AccountResponse;
import com.banking.accountsservice.dto.AccountProductView;
import com.banking.accountsservice.dto.AccountQuery;
import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.dto.BalanceResponse;
import com.banking.accountsservice.security.UserAuthenticationDetails;
import com.banking.accountsservice.service.AccountProductCatalog;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.FinancialDataService;
import com.banking.accountsservice.service.StatementExportService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongCounterBuilder;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.Tracer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@WebMvcTest(value = AccountController.class, excludeAutoConfiguration = {
    org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration.class,
    org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration.class
})
@ContextConfiguration(classes = {AccountController.class, AccountControllerTest.TestConfig.class})
@WithMockUser(username="testuser")
class AccountControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AccountService accountService;

    @MockitoBean
    private FinancialDataService financialDataService;

    @MockitoBean
    private StatementExportService statementExportService;

    @MockitoBean
    private AccountProductCatalog accountProductCatalog;

    @Autowired
    private ObjectMapper objectMapper;

    private AccountResponse testAccountResponse;
    private BalanceResponse testBalanceResponse;
    private AccountCreateRequest createRequest;
    private final Long testUserId = 1L;
    private final Long testAccountId = 1L;

    @BeforeEach
    void setUp() {
        testAccountResponse = new AccountResponse(
                testAccountId,
                testUserId,
                "123456789012",
                BigDecimal.valueOf(1000.00),
                "CHECKING",
                LocalDateTime.now(),
                LocalDateTime.now()
        );

        testBalanceResponse = new BalanceResponse(
                testAccountId,
                "123456789012",
                BigDecimal.valueOf(1000.00)
        );

        createRequest = new AccountCreateRequest("SAVINGS");

        // Manually set up the SecurityContext
        HttpServletRequest mockRequest = mock(HttpServletRequest.class);
        UserAuthenticationDetails userDetails = new UserAuthenticationDetails(mockRequest, testUserId);
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                "testuser", null, Collections.emptyList());
        authentication.setDetails(userDetails);
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    @Test
    void patchesStatusForAuthenticatedOwner() throws Exception {
        testAccountResponse.setStatus(Account.Status.FROZEN);
        when(accountService.updateAccount(testAccountId, testUserId, null, Account.Status.FROZEN))
                .thenReturn(testAccountResponse);

        mockMvc.perform(patch("/api/v1/accounts/{id}/status", testAccountId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"FROZEN\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FROZEN"));
    }

    @Test
    void deleteReturnsNoContentOnRepeatedClosure() throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            mockMvc.perform(delete("/api/v1/accounts/{id}", testAccountId))
                    .andExpect(status().isNoContent())
                    .andExpect(content().string(""));
        }
        verify(accountService, times(2)).updateAccount(testAccountId, testUserId, null, Account.Status.CLOSED);
    }

    @Test
    void getUserAccounts_Success() throws Exception {
        List<AccountResponse> accounts = Arrays.asList(testAccountResponse);
        when(accountService.getUserAccounts(testUserId)).thenReturn(accounts);

        mockMvc.perform(get("/api/v1/accounts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].accountNumber").value("123456789012"));

        verify(accountService).getUserAccounts(testUserId);
    }

    @Test
    void searchBindsFiltersAndSerializesPage() throws Exception {
        var query = new AccountQuery("CHECKING", Account.Status.ACTIVE, "checking", 0, 2, "id,asc");
        when(accountService.queryAccounts(testUserId, query, true)).thenReturn(
                new PageImpl<>(List.of(new AccountResponse()), PageRequest.of(0, 2, Sort.by("id")), 1));

        mockMvc.perform(get("/api/v1/accounts/search").param("q", "checking").param("type", "CHECKING")
                .param("status", "ACTIVE").param("page", "0").param("size", "2").param("sort", "id,asc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.pageable.pageSize").value(2))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.sort.sorted").value(true));
    }

    @Test
    void getAccountById_Success() throws Exception {
        when(accountService.getAccountById(testAccountId, testUserId)).thenReturn(testAccountResponse);

        mockMvc.perform(get("/api/v1/accounts/{accountId}", testAccountId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountNumber").value("123456789012"));

        verify(accountService).getAccountById(testAccountId, testUserId);
    }

    @Test
    void getAccountById_NotFound() throws Exception {
        when(accountService.getAccountById(anyLong(), anyLong())).thenThrow(new RuntimeException("Account not found"));

        mockMvc.perform(get("/api/v1/accounts/{accountId}", testAccountId))
                .andExpect(status().isNotFound());
    }

    @Test
    void getAccountBalance_Success() throws Exception {
        when(accountService.getAccountBalance(testAccountId, testUserId)).thenReturn(testBalanceResponse);

        mockMvc.perform(get("/api/v1/accounts/{accountId}/balance", testAccountId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(1000.00));
    }

    @Test
    void createAccount_Success() throws Exception {
        when(accountService.createAccount(any(AccountCreateRequest.class), eq(testUserId))).thenReturn(testAccountResponse);

        mockMvc.perform(post("/api/v1/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accountNumber").value("123456789012"));
    }

    @Test
    void createAccount_NicknameIsTrimmedBeforeValidationLikeRename() throws Exception {
        when(accountService.createAccount(any(AccountCreateRequest.class), eq(testUserId))).thenReturn(testAccountResponse);

        mockMvc.perform(post("/api/v1/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountType\": \"SAVINGS\", \"nickname\": \"  Holiday fund \"}"))
                .andExpect(status().isCreated());

        verify(accountService).createAccount(argThat(request -> "Holiday fund".equals(request.getNickname())),
                eq(testUserId));
    }

    @Test
    void createAccount_OpeningBalanceAboveCapRejectedForCustomer() throws Exception {
        mockMvc.perform(post("/api/v1/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountType\": \"SAVINGS\", \"initialBalance\": 1000000.00}"))
                .andExpect(status().isBadRequest());

        verify(accountService, never()).createAccount(any(), anyLong());
    }

    @Test
    void createAccount_ZeroOpeningBalanceAllowedForCustomer() throws Exception {
        when(accountService.createAccount(any(AccountCreateRequest.class), eq(testUserId))).thenReturn(testAccountResponse);

        mockMvc.perform(post("/api/v1/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountType\": \"SAVINGS\", \"initialBalance\": 0}"))
                .andExpect(status().isCreated());
    }

    @Test
    void createAccount_OpeningBalanceWithinCapAllowedForCustomer() throws Exception {
        when(accountService.createAccount(any(AccountCreateRequest.class), eq(testUserId))).thenReturn(testAccountResponse);

        mockMvc.perform(post("/api/v1/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountType\": \"CHECKING\", \"initialBalance\": 5000.00}"))
                .andExpect(status().isCreated());
    }

    @Test
    void createAccount_NonZeroOpeningBalanceAllowedForAdmin() throws Exception {
        authenticateWithRoles("ROLE_ADMIN");
        when(accountService.createAccount(any(AccountCreateRequest.class), eq(testUserId))).thenReturn(testAccountResponse);

        mockMvc.perform(post("/api/v1/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountType\": \"SAVINGS\", \"initialBalance\": 250000.00}"))
                .andExpect(status().isCreated());
    }

    @Test
    void createAccount_InvalidInput() throws Exception {
        AccountCreateRequest invalidRequest = new AccountCreateRequest("");

        mockMvc.perform(post("/api/v1/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(invalidRequest)))
                .andExpect(status().isBadRequest());

        verify(accountService, never()).createAccount(any(), anyLong());
    }

    @Test
    void updateBalance_ForbiddenForCustomer() throws Exception {
        mockMvc.perform(put("/api/v1/accounts/{accountId}/balance", testAccountId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\": 1500.00}"))
                .andExpect(status().isForbidden());

        verify(accountService, never()).updateBalance(any(), any(), any());
    }

    @Test
    void updateBalance_SuccessForAdmin() throws Exception {
        authenticateWithRoles("ROLE_ADMIN");
        when(accountService.updateBalance(eq(testAccountId), any(BigDecimal.class), eq(testUserId))).thenReturn(true);

        mockMvc.perform(put("/api/v1/accounts/{accountId}/balance", testAccountId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\": 1500.00}"))
                .andExpect(status().isOk());
    }

    @Test
    void updateBalance_AdminAccountNotFound() throws Exception {
        authenticateWithRoles("ROLE_ADMIN");
        when(accountService.updateBalance(eq(testAccountId), any(BigDecimal.class), eq(testUserId)))
                .thenThrow(new RuntimeException("Account not found or access denied"));

        mockMvc.perform(put("/api/v1/accounts/{accountId}/balance", testAccountId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\": 1500.00}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void listProductsReturnsTheCatalogue() throws Exception {
        when(accountProductCatalog.list()).thenReturn(List.of(new AccountProductView(
                "SAVINGS", "Savings account", "Deposit account.", "0.0250", "0.00", "MONTH_END", "NONE", "ACT_365F")));

        mockMvc.perform(get("/api/v1/accounts/products"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].code").value("SAVINGS"))
                .andExpect(jsonPath("$[0].annualInterestRate").value("0.0250"))
                .andExpect(jsonPath("$[0].interestPosting").value("MONTH_END"))
                .andExpect(jsonPath("$[0].accrualBasis").value("ACT_365F"));
    }

    @Test
    void renameAccountReturnsTheLabel() throws Exception {
        testAccountResponse.setNickname("Bills");
        when(accountService.rename(testAccountId, testUserId, "Bills")).thenReturn(testAccountResponse);

        mockMvc.perform(patch("/api/v1/accounts/{accountId}/nickname", testAccountId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"Bills\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value("Bills"));
    }

    private void authenticateWithRoles(String... authorities) {
        UserAuthenticationDetails userDetails = new UserAuthenticationDetails(mock(HttpServletRequest.class), testUserId);
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                "testuser", null, java.util.Arrays.stream(authorities)
                        .map(org.springframework.security.core.authority.SimpleGrantedAuthority::new)
                        .toList());
        authentication.setDetails(userDetails);
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }


    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        public Tracer tracer() {
            Tracer mockTracer = mock(Tracer.class);
            SpanBuilder mockSpanBuilder = mock(SpanBuilder.class);
            Span mockSpan = mock(Span.class);
            lenient().when(mockTracer.spanBuilder(anyString())).thenReturn(mockSpanBuilder);
            lenient().when(mockSpanBuilder.startSpan()).thenReturn(mockSpan);
            return mockTracer;
        }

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
        public Meter meter() {
            Meter mockMeter = mock(Meter.class);
            LongCounterBuilder mockBuilder = mock(LongCounterBuilder.class);
            LongCounter mockCounter = mock(LongCounter.class);
            lenient().when(mockMeter.counterBuilder(anyString())).thenReturn(mockBuilder);
            lenient().when(mockBuilder.build()).thenReturn(mockCounter);
            return mockMeter;
        }
    }
}