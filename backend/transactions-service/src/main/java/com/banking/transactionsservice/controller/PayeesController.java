package com.banking.transactionsservice.controller;

import com.banking.transactionsservice.contract.ContractJson;
import com.banking.transactionsservice.contract.PayeesApi;
import com.banking.transactionsservice.contract.model.Biller;
import com.banking.transactionsservice.contract.model.Payee;
import com.banking.transactionsservice.contract.model.PayeeCreateRequest;
import com.banking.transactionsservice.contract.model.PayeePaymentRequest;
import com.banking.transactionsservice.contract.model.PayeeNameCheck;
import com.banking.transactionsservice.contract.model.PayeeNameCheckRequest;
import com.banking.transactionsservice.contract.model.PaymentFrequency;
import com.banking.transactionsservice.contract.model.PaymentRail;
import com.banking.transactionsservice.contract.model.ScheduledPayment;
import com.banking.transactionsservice.contract.model.ScheduledPaymentRequest;
import com.banking.transactionsservice.contract.model.ScheduledPaymentRun;
import com.banking.transactionsservice.contract.model.TransactionResponse;
import com.banking.transactionsservice.payees.PayeeService;
import com.banking.transactionsservice.scheduled.ScheduledPaymentService;
import com.banking.transactionsservice.security.UserAuthenticationDetails;
import com.banking.transactionsservice.service.CodedProblemException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** Saved payees, the BPAY biller lookup, the payee name check, and payments to a payee now or on a schedule. */
@RestController
public class PayeesController implements PayeesApi {
    private final PayeeService payees;
    private final ScheduledPaymentService schedules;
    private final ContractJson contractJson;

    public PayeesController(PayeeService payees, ScheduledPaymentService schedules, ContractJson contractJson) {
        this.payees = payees;
        this.schedules = schedules;
        this.contractJson = contractJson;
    }

    @Override
    public ResponseEntity<List<Payee>> listPayees() {
        return ResponseEntity.ok(payees.list(userId()).stream().map(PayeesController::toContract).toList());
    }

    @Override
    public ResponseEntity<Payee> createPayee(PayeeCreateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(toContract(payees.create(userId(), request)));
    }

    @Override
    public ResponseEntity<Void> deletePayee(UUID payeeId) {
        payees.delete(userId(), payeeId);
        return ResponseEntity.noContent().build();
    }

    @Override
    public ResponseEntity<Biller> getBiller(String billerCode) {
        var biller = payees.biller(billerCode);
        return ResponseEntity.ok(new Biller(biller.code(), biller.name()));
    }

    @Override
    public ResponseEntity<TransactionResponse> payPayee(String idempotencyKey, PayeePaymentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(contractJson.convert(payees.pay(userId(), request, current()), TransactionResponse.class));
    }

    @Override
    public ResponseEntity<PayeeNameCheck> checkPayeeName(PayeeNameCheckRequest request) {
        var match = payees.checkName(userId(), request);
        var body = new PayeeNameCheck(PayeeNameCheck.ResultEnum.valueOf(match.result().name()));
        body.setAccountName(match.accountName());
        return ResponseEntity.ok(body);
    }

    @Override
    public ResponseEntity<List<ScheduledPayment>> listScheduledPayments() {
        return ResponseEntity.ok(schedules.list(userId()).stream().map(PayeesController::toContract).toList());
    }

    @Override
    public ResponseEntity<ScheduledPayment> createScheduledPayment(String idempotencyKey, ScheduledPaymentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(toContract(schedules.create(userId(), request, idempotencyKey, current())));
    }

    @Override
    public ResponseEntity<Void> cancelScheduledPayment(UUID scheduledPaymentId) {
        schedules.cancel(userId(), scheduledPaymentId);
        return ResponseEntity.noContent().build();
    }

    private static HttpServletRequest current() {
        return ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
    }

    private static ScheduledPayment toContract(com.banking.transactionsservice.scheduled.ScheduledPayment payment) {
        var body = new ScheduledPayment(payment.id(), payment.fromAccountId(), payment.payeeId(),
                PaymentRail.valueOf(payment.rail().name()), payment.payeeName(), payment.payeeDestination(),
                payment.amount().toPlainString(), PaymentFrequency.valueOf(payment.frequency().name()),
                payment.startDate(), ScheduledPayment.StatusEnum.valueOf(payment.status().name()));
        body.setReference(payment.reference());
        body.setEndDate(payment.endDate());
        body.setNextDate(payment.nextDate());
        var last = payment.lastRun();
        if (last != null) {
            var run = new ScheduledPaymentRun(last.date(), ScheduledPaymentRun.OutcomeEnum.valueOf(last.outcome().name()));
            run.setTransactionId(last.transactionId());
            run.setFailureCode(last.failureCode());
            run.setFailureDetail(last.failureDetail());
            body.setLastRun(run);
        }
        return body;
    }

    private static Payee toContract(com.banking.transactionsservice.payees.Payee payee) {
        var body = new Payee(payee.getId(), PaymentRail.valueOf(payee.getRail().name()), payee.getName(),
                payee.getDestination(), payee.getCreatedAt().atOffset(ZoneOffset.UTC));
        body.setBsb(payee.getBsb());
        body.setAccountNumber(payee.getAccountNumber());
        body.setPayId(payee.getPayId());
        body.setBillerCode(payee.getBillerCode());
        body.setCrn(payee.getCrn());
        return body;
    }

    private static long userId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getDetails() instanceof UserAuthenticationDetails user) {
            return user.getUserId();
        }
        throw new CodedProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to continue");
    }
}
