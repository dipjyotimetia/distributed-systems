package com.banking.transactionsservice.controller;

import com.banking.transactionsservice.contract.ContractJson;
import com.banking.transactionsservice.contract.TransactionAdminApi;
import com.banking.transactionsservice.contract.model.TransactionResponse;
import com.banking.transactionsservice.service.TransactionService;
import com.banking.transactionsservice.service.TransferHoldService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TransactionAdminController implements TransactionAdminApi {
    private final TransferHoldService holds;
    private final TransactionService transactions;
    private final ContractJson contractJson;

    public TransactionAdminController(TransferHoldService holds, TransactionService transactions,
                                      ContractJson contractJson) {
        this.holds = holds;
        this.transactions = transactions;
        this.contractJson = contractJson;
    }

    @Override
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<TransactionResponse> releaseHeldTransfer(Long id) {
        return ResponseEntity.ok(convert(holds.release(id, adminId())));
    }

    @Override
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<TransactionResponse> rejectHeldTransfer(Long id) {
        return ResponseEntity.ok(convert(holds.reject(id, adminId())));
    }

    private static long adminId() {
        var authentication = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getDetails() instanceof
                com.banking.transactionsservice.security.UserAuthenticationDetails user) {
            return user.getUserId();
        }
        throw new com.banking.transactionsservice.service.CodedProblemException(
                org.springframework.http.HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to continue");
    }

    private TransactionResponse convert(com.banking.transactionsservice.entity.Transaction transaction) {
        return contractJson.convert(transactions.convertToResponse(transaction), TransactionResponse.class);
    }
}
