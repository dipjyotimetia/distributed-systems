package com.banking.transactionsservice.integration;

import com.banking.transactionsservice.client.AccountCurrencyClient;
import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.contract.model.PayeeCreateRequest;
import com.banking.transactionsservice.contract.model.PayeePaymentRequest;
import com.banking.transactionsservice.contract.model.PaymentRail;
import com.banking.transactionsservice.dto.TransactionResponse;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.payees.Payee;
import com.banking.transactionsservice.payees.PayeeService;
import com.banking.transactionsservice.repository.TransactionRepository;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.InsufficientFundsException;
import com.banking.transactionsservice.service.MovementCoordinator.Action;
import com.banking.transactionsservice.service.PaymentComplianceService;
import fraud.v1.Fraud.FraudCheckResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Runs against H2 by default and against Postgres, with migrations applied, when MICROSVC_TX_POSTGRES_URL is set. */
@SpringBootTest
@ActiveProfiles("test")
class PayeePaymentsIntegrationTest {
    @Autowired private PayeeService payees;
    @Autowired private TransactionRepository repository;
    @MockitoBean private AccountsServiceClient accounts;
    @MockitoBean private AccountCurrencyClient currencies;
    @MockitoBean private FraudServiceClient fraud;
    @MockitoBean private PaymentComplianceService compliance;

    private long user;

    @BeforeEach
    void setUp() {
        user = 1_000_000L + Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);
        when(currencies.currencyOf(anyLong(), any())).thenReturn("AUD");
        screening(true);
    }

    private void screening(boolean approved) {
        when(fraud.checkTransaction(anyString(), anyString(), anyDouble(), anyString(), anyString()))
                .thenReturn(FraudCheckResponse.newBuilder().setApproved(approved).setReason("rule").build());
    }

    private Payee account(String number) {
        var request = new PayeeCreateRequest(PaymentRail.ACCOUNT);
        request.setName("Sam Lee");
        request.setBsb("062-000");
        request.setAccountNumber(number);
        return payees.create(user, request);
    }

    private Payee bpay() {
        var request = new PayeeCreateRequest(PaymentRail.BPAY);
        request.setBillerCode("104521");
        request.setCrn("1234566");
        return payees.create(user, request);
    }

    private TransactionResponse pay(Payee payee, String amount, String reference, String key) {
        var request = new PayeePaymentRequest(7L, payee.getId(), amount);
        request.setReference(reference);
        var http = new MockHttpServletRequest();
        http.addHeader("Idempotency-Key", key);
        return payees.pay(user, request, http);
    }

    private static String code(HttpStatus status, org.junit.jupiter.api.function.Executable call) {
        var refused = assertThrows(CodedProblemException.class, call);
        assertEquals(status, refused.getStatusCode());
        return refused.code();
    }

    @Test
    void paymentDebitsTheAccountAndKeepsItsOwnCopyOfThePayee() {
        Payee payee = account("12345678");
        TransactionResponse paid = pay(payee, "84.50", "Rent", "k1");

        assertEquals(TransactionStatus.COMPLETED, paid.getStatus());
        assertEquals(84.5, paid.getAmount());
        assertNotNull(paid.getCreatedAt());
        verify(accounts).applyMovement(any(), eq(Action.COMMIT),
                argThat(movement -> movement.fromAccountId() == 7L && movement.toAccountId() == null));
        verify(compliance).verifyPayeeCompliance(7L, "Sam Lee", "062-000 12345678");

        payees.delete(user, payee.getId());
        Transaction stored = repository.findById(paid.getId()).orElseThrow();
        assertEquals("062-000 12345678", stored.getPayeeDestination());
        assertEquals("Sam Lee", stored.getCounterpartyName());
        assertEquals("Rent", stored.getDescription());
        assertEquals(Transaction.TransactionCategory.TRANSFER, stored.getCategory());
    }

    @Test
    void retryReturnsTheSamePaymentAndTheKeyCannotPaySomeoneElse() {
        Payee first = account("12345678");
        Payee second = account("87654321");
        var paid = pay(first, "20", null, "same");
        assertEquals(paid.getId(), pay(first, "20.00", null, "same").getId());
        verify(accounts, times(1)).applyMovement(any(), eq(Action.COMMIT), any());

        var conflict = assertThrows(ResponseStatusException.class, () -> pay(second, "20", null, "same"));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
    }

    @Test
    void bpayTakesItsNameAndCategoryFromTheBiller() {
        Payee biller = bpay();
        assertEquals("Southern Light Energy", biller.getName());
        var paid = pay(biller, "210.35", null, "bill");
        assertEquals(Transaction.TransactionCategory.UTILITIES, paid.getCategory());
        assertEquals("Biller 104521 Ref 1234566", paid.getPayeeDestination());
        assertEquals("PAYMENT_INVALID", code(HttpStatus.UNPROCESSABLE_ENTITY, () -> pay(biller, "1", "note", "bill2")));

        var unknown = new PayeeCreateRequest(PaymentRail.BPAY);
        unknown.setBillerCode("999999");
        unknown.setCrn("1234566");
        assertEquals("BILLER_NOT_FOUND", code(HttpStatus.NOT_FOUND, () -> payees.create(user, unknown)));
    }

    @Test
    void largePaymentIsHeldWithNoLedgerEffect() {
        var held = pay(account("12345678"), "10000", null, "large");
        assertEquals(TransactionStatus.HELD, held.getStatus());
        assertEquals("062-000 12345678", held.getPayeeDestination());
        verify(accounts, never()).applyMovement(any(), any(), any());
    }

    @Test
    void refusalsMoveNothing() {
        Payee payee = account("12345678");
        for (String amount : new String[] {"0", "1.005", "-5", "1e3"}) {
            assertEquals("PAYMENT_INVALID",
                    code(HttpStatus.UNPROCESSABLE_ENTITY, () -> pay(payee, amount, null, "bad")));
        }
        assertEquals("PAYMENT_INVALID", code(HttpStatus.UNPROCESSABLE_ENTITY,
                () -> pay(payee, "5", "nineteen characters", "long")));
        when(currencies.currencyOf(eq(7L), any())).thenReturn("USD");
        assertEquals("PAYMENT_CURRENCY_UNSUPPORTED",
                code(HttpStatus.UNPROCESSABLE_ENTITY, () -> pay(payee, "5", null, "usd")));
        when(currencies.currencyOf(eq(7L), any())).thenReturn("AUD");
        screening(false);
        assertEquals("FRAUD_REJECTED", code(HttpStatus.UNPROCESSABLE_ENTITY, () -> pay(payee, "5", null, "fraud")));
        screening(true);
        doThrow(new InsufficientFundsException("Insufficient funds")).when(accounts)
                .applyMovement(any(), eq(Action.RESERVE), any());
        assertEquals("INSUFFICIENT_FUNDS", code(HttpStatus.BAD_REQUEST, () -> pay(payee, "5", null, "poor")));
        assertTrue(repository.findByUserIdOrderByCreatedAtDesc(user).isEmpty());
    }

    @Test
    void payeesBelongToOneCustomer() {
        Payee payee = account("12345678");
        assertEquals("PAYEE_EXISTS", code(HttpStatus.CONFLICT, () -> account("12345678")));
        assertEquals("PAYEE_NOT_FOUND", code(HttpStatus.NOT_FOUND, () -> payees.delete(user + 1, payee.getId())));
        var request = new PayeePaymentRequest(7L, payee.getId(), "5");
        assertEquals("PAYEE_NOT_FOUND",
                code(HttpStatus.NOT_FOUND, () -> payees.pay(user + 1, request, new MockHttpServletRequest())));
        assertEquals(1, payees.list(user).size());
    }

    @Test
    void thisBanksOwnBsbIsRefused() {
        var request = new PayeeCreateRequest(PaymentRail.ACCOUNT);
        request.setName("Sam Lee");
        request.setBsb("999001");
        request.setAccountNumber("123456789");
        assertEquals("PAYEE_SAME_BANK_UNSUPPORTED",
                code(HttpStatus.UNPROCESSABLE_ENTITY, () -> payees.create(user, request)));
    }
}
