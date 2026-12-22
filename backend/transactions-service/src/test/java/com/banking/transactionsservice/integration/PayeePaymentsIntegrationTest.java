package com.banking.transactionsservice.integration;

import com.banking.transactionsservice.client.AccountCurrencyClient;
import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.AccountsServiceClient.Destination;
import com.banking.transactionsservice.client.CustomerDirectory;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.contract.model.PayeeCreateRequest;
import com.banking.transactionsservice.contract.model.PayeeNameCheckRequest;
import com.banking.transactionsservice.contract.model.PayeePaymentRequest;
import com.banking.transactionsservice.contract.model.PaymentFrequency;
import com.banking.transactionsservice.contract.model.PaymentRail;
import com.banking.transactionsservice.contract.model.ScheduledPaymentRequest;
import com.banking.transactionsservice.dto.TransactionResponse;
import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.payees.NameMatch;
import com.banking.transactionsservice.payees.Payee;
import com.banking.transactionsservice.payees.PayeeService;
import com.banking.transactionsservice.repository.TransactionRepository;
import com.banking.transactionsservice.scheduled.ScheduledPayment;
import com.banking.transactionsservice.scheduled.ScheduledPayment.Outcome;
import com.banking.transactionsservice.scheduled.ScheduledPaymentService;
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

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Runs against H2 by default and against Postgres, with migrations applied, when MICROSVC_TX_POSTGRES_URL is set. */
@SpringBootTest
@ActiveProfiles("test")
class PayeePaymentsIntegrationTest {
    @Autowired private PayeeService payees;
    @Autowired private ScheduledPaymentService schedules;
    @Autowired private TransactionRepository repository;
    @MockitoBean private AccountsServiceClient accounts;
    @MockitoBean private AccountCurrencyClient currencies;
    @MockitoBean private FraudServiceClient fraud;
    @MockitoBean private CustomerDirectory customers;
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

    private Payee customer(long owner, long accountId, String number) {
        when(accounts.resolve("999001", number))
                .thenReturn(Optional.of(new Destination(accountId, owner, "AUD", true)));
        var request = new PayeeCreateRequest(PaymentRail.ACCOUNT);
        request.setName("Sam Lee");
        request.setBsb("999001");
        request.setAccountNumber(number);
        return payees.create(user, request);
    }

    @Test
    void aCustomerOfThisBankIsCreditedInTheSameMovementAndSeesTheDeposit() {
        long other = user + 1;
        when(customers.nameOf(user)).thenReturn(Optional.of("Zoe Chan"));
        var paid = pay(customer(other, 88L, "123456789"), "30", "Rent", "internal");

        assertEquals(TransactionStatus.COMPLETED, paid.getStatus());
        verify(accounts).applyMovement(any(), eq(Action.RESERVE), argThat(movement -> movement.fromAccountId() == 7L
                && movement.toAccountId() == 88L && movement.toUserId() == other
                && movement.fromNarrative().contains("Sam Lee") && movement.toNarrative().contains("Zoe Chan")));
        var received = repository.findByUserIdOrderByCreatedAtDesc(other);
        assertEquals(1, received.size());
        assertEquals("Zoe Chan", received.getFirst().getCounterpartyName());
        assertEquals(88L, received.getFirst().getToAccountId());
        assertEquals(Transaction.TransactionType.DEPOSIT, received.getFirst().getType());
    }

    @Test
    void anAccountHereMustExistBelongToSomeoneElseAndBeOpenForDeposits() {
        assertEquals("PAYEE_OWN_ACCOUNT",
                code(HttpStatus.UNPROCESSABLE_ENTITY, () -> customer(user, 88L, "111111111")));
        when(accounts.resolve("999001", "222222222")).thenReturn(Optional.empty());
        var unknown = new PayeeCreateRequest(PaymentRail.ACCOUNT);
        unknown.setName("Sam Lee");
        unknown.setBsb("999001");
        unknown.setAccountNumber("222222222");
        assertEquals("PAYEE_INVALID", code(HttpStatus.UNPROCESSABLE_ENTITY, () -> payees.create(user, unknown)));

        Payee payee = customer(user + 1, 88L, "333333333");
        when(accounts.resolve("999001", "333333333"))
                .thenReturn(Optional.of(new Destination(88L, user + 1, "AUD", false)));
        assertEquals("PAYEE_ACCOUNT_UNAVAILABLE",
                code(HttpStatus.UNPROCESSABLE_ENTITY, () -> pay(payee, "5", null, "frozen")));
        assertTrue(repository.findByUserIdOrderByCreatedAtDesc(user).isEmpty());
    }

    @Test
    void creditCardsCannotPay() {
        doThrow(new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "CREDIT_CARD_PURCHASES_ONLY", "no"))
                .when(currencies).requirePayable(eq(7L), any());
        Payee payee = account("12345678");
        assertEquals("CREDIT_CARD_PURCHASES_ONLY",
                code(HttpStatus.UNPROCESSABLE_ENTITY, () -> pay(payee, "5", null, "card")));
    }

    @Test
    void nameCheckComparesOnlyAccountsAtThisBank() {
        var request = new PayeeNameCheckRequest("Sam Lee", "062-000", "12345678");
        assertEquals(NameMatch.Result.UNAVAILABLE, payees.checkName(user, request).result());

        when(accounts.resolve("999001", "123456789"))
                .thenReturn(Optional.of(new Destination(88L, user + 1, "AUD", true)));
        when(customers.nameOf(user + 1)).thenReturn(Optional.of("Samuel Lee"));
        var here = new PayeeNameCheckRequest("S Lee", "999-001", "123456789");
        assertEquals(new NameMatch(NameMatch.Result.CLOSE_MATCH, "Samuel Lee"), payees.checkName(user, here));
        here.setName("Priya Nair");
        assertEquals(new NameMatch(NameMatch.Result.NO_MATCH, null), payees.checkName(user, here));
    }

    // ---- scheduled payments ---------------------------------------------------------------------------------

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Australia/Sydney"));
    }

    private ScheduledPayment schedule(Payee payee, String key, PaymentFrequency frequency, LocalDate start, LocalDate end) {
        var request = new ScheduledPaymentRequest(7L, payee.getId(), "20.00", frequency, start);
        request.setEndDate(end);
        return schedules.create(user, request, key, new MockHttpServletRequest());
    }

    @Test
    void aDuePaymentIsMadeOnceAndTheScheduleMovesOn() {
        Payee payee = account("12345678");
        var weekly = schedule(payee, "w1", PaymentFrequency.WEEKLY, today(), null);
        assertEquals(weekly.id(), schedule(payee, "w1", PaymentFrequency.WEEKLY, today(), null).id());
        assertEquals("IDEMPOTENCY_KEY_REUSED", code(HttpStatus.CONFLICT,
                () -> schedule(payee, "w1", PaymentFrequency.MONTHLY, today(), null)));
        var later = schedule(payee, "w2", PaymentFrequency.ONCE, today().plusDays(3), null);
        assertEquals("PAYEE_HAS_SCHEDULED_PAYMENTS", code(HttpStatus.CONFLICT, () -> payees.delete(user, payee.getId())));

        schedules.payDue();
        schedules.payDue();
        var paid = repository.findByUserIdOrderByCreatedAtDesc(user);
        assertEquals(1, paid.size());
        var after = schedules.list(user).stream().filter(s -> s.id().equals(weekly.id())).findFirst().orElseThrow();
        assertEquals(today().plusWeeks(1), after.nextDate());
        assertEquals(new ScheduledPayment.Run(today(), Outcome.PAID, paid.getFirst().getId(), null, null), after.lastRun());

        schedules.cancel(user, weekly.id());
        schedules.cancel(user, weekly.id());
        schedules.cancel(user, later.id());
        assertEquals("SCHEDULED_PAYMENT_NOT_FOUND",
                code(HttpStatus.NOT_FOUND, () -> schedules.cancel(user + 1, weekly.id())));
        payees.delete(user, payee.getId());
    }

    @Test
    void aRefusedPaymentIsRecordedAndNotRepeated() {
        Payee payee = account("12345678");
        doThrow(new InsufficientFundsException("Insufficient funds")).when(accounts)
                .applyMovement(any(), eq(Action.RESERVE), any());
        schedule(payee, "poor", PaymentFrequency.ONCE, today(), null);
        schedules.payDue();
        schedules.payDue();
        var settled = schedules.list(user).getFirst();
        assertEquals(ScheduledPayment.Status.FINISHED, settled.status());
        assertEquals(Outcome.FAILED, settled.lastRun().outcome());
        assertEquals("INSUFFICIENT_FUNDS", settled.lastRun().failureCode());
        verify(accounts, times(1)).applyMovement(any(), eq(Action.RESERVE), any());
    }

    @Test
    void anUnknownOutcomeStaysOpenForARetry() {
        Payee payee = account("12345678");
        doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "down")).when(accounts)
                .applyMovement(any(), eq(Action.RESERVE), any());
        schedule(payee, "down", PaymentFrequency.ONCE, today(), null);
        schedules.payDue();
        var open = schedules.list(user).getFirst();
        assertEquals(ScheduledPayment.Status.ACTIVE, open.status());
        assertEquals(today(), open.nextDate());
        assertNull(open.lastRun());
    }

    @Test
    void scheduleDatesAreChecked() {
        Payee payee = account("12345678");
        for (LocalDate start : new LocalDate[] {today().minusDays(1), today().plusYears(1).plusDays(1)}) {
            assertEquals("SCHEDULE_INVALID", code(HttpStatus.UNPROCESSABLE_ENTITY,
                    () -> schedule(payee, "bad", PaymentFrequency.WEEKLY, start, null)));
        }
        assertEquals("SCHEDULE_INVALID", code(HttpStatus.UNPROCESSABLE_ENTITY,
                () -> schedule(payee, "bad", PaymentFrequency.ONCE, today(), today().plusDays(5))));
    }
}
