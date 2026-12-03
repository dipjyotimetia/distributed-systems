package com.banking.transactionsservice.controller;

import com.banking.transactionsservice.contract.ContractJson;
import com.banking.transactionsservice.dto.TransactionResponse;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.mandates.MandateRow;
import com.banking.transactionsservice.mandates.MandateService;
import com.banking.transactionsservice.mandates.MandateTerms;
import com.banking.transactionsservice.security.UserAuthenticationDetails;
import com.banking.transactionsservice.service.CodedProblemException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(value = AgentMandatesController.class, excludeAutoConfiguration = {
        org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration.class,
        org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration.class
})
@ContextConfiguration(classes = {AgentMandatesController.class, com.banking.transactionsservice.advice.GlobalExceptionHandler.class,
        AgentMandatesControllerTest.TestConfig.class})
class AgentMandatesControllerTest {
    static class TestConfig {
        @Bean
        ContractJson contractJson() {
            return new ContractJson();
        }
    }

    private static final long USER = 42L;
    private static final UUID ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @Autowired private MockMvc mockMvc;
    @MockitoBean private MandateService service;

    @BeforeEach
    void authenticate() {
        var authentication = new UsernamePasswordAuthenticationToken("customer", null, Collections.emptyList());
        authentication.setDetails(new UserAuthenticationDetails(mock(HttpServletRequest.class), USER));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private static MandateRow row() {
        var terms = new MandateTerms(ID, USER, 7, List.of(10L, 20L), "AUD", new BigDecimal("100.0000"),
                new BigDecimal("300.0000"), 5, new BigDecimal("50.0000"), Instant.now().plusSeconds(3600));
        return new MandateRow(terms, "groceries", "ACTIVE", new BigDecimal("40.0000"), 1, "sig", Instant.now(), null);
    }

    private static TransactionResponse transaction() {
        var response = new TransactionResponse();
        response.setId(99L);
        response.setUserId(USER);
        response.setFromAccountId(7L);
        response.setToAccountId(10L);
        response.setAmount(40.0);
        response.setType(Transaction.TransactionType.TRANSFER);
        response.setStatus(Transaction.TransactionStatus.COMPLETED);
        return response;
    }

    private static final String PAYMENT = """
            {"toAccountId":10,"amount":"40.00","currency":"AUD","agentRunId":"agent-pay-u42-abc"}""";

    @Test
    void getRendersMoneyAsStringsAndStatus() throws Exception {
        when(service.get(USER, ID)).thenReturn(row());
        mockMvc.perform(get("/api/v1/transactions/mandates/" + ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(ID.toString()))
                .andExpect(jsonPath("$.maxAmountPerPayment").value("100.00"))
                .andExpect(jsonPath("$.usedAmount").value("40.00"))
                .andExpect(jsonPath("$.remainingAmount").value("260.00"))
                .andExpect(jsonPath("$.stepUpThreshold").value("50.00"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.payeeAccountIds[1]").value(20));
    }

    @Test
    void listIsAnArray() throws Exception {
        when(service.list(USER)).thenReturn(List.of(row()));
        mockMvc.perform(get("/api/v1/transactions/mandates"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].purpose").value("groceries"));
    }

    @Test
    void firstPaymentIs201AndAReplayIs200() throws Exception {
        when(service.pay(eq(USER), eq(ID), any(), eq("agentpay:wf-1"), any(HttpServletRequest.class)))
                .thenReturn(new MandateService.PaymentOutcome(transaction(), false));
        when(service.pay(eq(USER), eq(ID), any(), eq("agentpay:wf-2"), any(HttpServletRequest.class)))
                .thenReturn(new MandateService.PaymentOutcome(transaction(), true));
        mockMvc.perform(post("/api/v1/transactions/mandates/" + ID + "/payments")
                        .header("Idempotency-Key", "agentpay:wf-1").contentType(MediaType.APPLICATION_JSON).content(PAYMENT))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(99));
        mockMvc.perform(post("/api/v1/transactions/mandates/" + ID + "/payments")
                        .header("Idempotency-Key", "agentpay:wf-2").contentType(MediaType.APPLICATION_JSON).content(PAYMENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(99));
    }

    @Test
    void paymentWithoutAnIdempotencyKeyIsRejected() throws Exception {
        mockMvc.perform(post("/api/v1/transactions/mandates/" + ID + "/payments")
                        .contentType(MediaType.APPLICATION_JSON).content(PAYMENT))
                .andExpect(status().isBadRequest());
    }

    @Test
    void refusalsAreProblemJsonWithTheirCode() throws Exception {
        when(service.pay(eq(USER), eq(ID), any(), eq("k"), any(HttpServletRequest.class)))
                .thenThrow(new CodedProblemException(HttpStatus.PRECONDITION_REQUIRED, "MANDATE_STEP_UP_REQUIRED", "confirm"));
        mockMvc.perform(post("/api/v1/transactions/mandates/" + ID + "/payments")
                        .header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON).content(PAYMENT))
                .andExpect(status().isPreconditionRequired())
                .andExpect(jsonPath("$.code").value("MANDATE_STEP_UP_REQUIRED"));
    }

    @Test
    void createReturns201() throws Exception {
        when(service.create(eq(USER), any(), any(HttpServletRequest.class))).thenReturn(row());
        mockMvc.perform(post("/api/v1/transactions/mandates").contentType(MediaType.APPLICATION_JSON).content("""
                        {"fromAccountId":7,"payeeAccountIds":[10,20],"currency":"AUD","maxAmountPerPayment":"100",
                         "maxTotalAmount":"300","maxUses":5,"validUntil":"2099-01-01T00:00:00Z","purpose":"groceries"}"""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }
}
