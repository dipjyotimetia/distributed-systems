package com.banking.transactionsservice.controller;

import com.banking.transactionsservice.contract.ContractJson;
import com.banking.transactionsservice.contract.PayeesApi;
import com.banking.transactionsservice.contract.model.Biller;
import com.banking.transactionsservice.contract.model.Payee;
import com.banking.transactionsservice.contract.model.PayeeCreateRequest;
import com.banking.transactionsservice.contract.model.PayeePaymentRequest;
import com.banking.transactionsservice.contract.model.PaymentRail;
import com.banking.transactionsservice.contract.model.TransactionResponse;
import com.banking.transactionsservice.payees.PayeeService;
import com.banking.transactionsservice.security.UserAuthenticationDetails;
import com.banking.transactionsservice.service.CodedProblemException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** Saved payees, the BPAY biller lookup, and payments to a payee. */
@RestController
public class PayeesController implements PayeesApi {
    private final PayeeService payees;
    private final ContractJson contractJson;

    public PayeesController(PayeeService payees, ContractJson contractJson) {
        this.payees = payees;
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
        var current = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(contractJson.convert(payees.pay(userId(), request, current), TransactionResponse.class));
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
