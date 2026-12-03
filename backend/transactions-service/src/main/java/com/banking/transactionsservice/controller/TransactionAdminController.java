package com.banking.transactionsservice.controller;

import com.banking.transactionsservice.contract.ContractJson;
import com.banking.transactionsservice.contract.TransactionAdminApi;
import com.banking.transactionsservice.contract.model.HeldAiReview;
import com.banking.transactionsservice.contract.model.HeldAiReviewRequest;
import com.banking.transactionsservice.contract.model.HeldAiReviewSummary;
import com.banking.transactionsservice.contract.model.HeldReviewContext;
import com.banking.transactionsservice.contract.model.HeldTransferList;
import com.banking.transactionsservice.contract.model.HeldTransferListItem;
import com.banking.transactionsservice.contract.model.TransactionResponse;
import com.banking.transactionsservice.service.HeldReviewService;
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
    private final HeldReviewService reviews;

    public TransactionAdminController(TransferHoldService holds, TransactionService transactions,
                                      ContractJson contractJson, HeldReviewService reviews) {
        this.holds = holds;
        this.transactions = transactions;
        this.contractJson = contractJson;
        this.reviews = reviews;
    }

    @Override
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<HeldTransferList> listHeldTransfers(Integer limit, Long beforeId) {
        var page = reviews.listHeld(limit, beforeId);
        var items = page.rows().stream().map(row -> {
            var item = new HeldTransferListItem(
                    contractJson.convert(row.transaction(), TransactionResponse.class));
            if (row.riskLevel() != null) {
                item.setAiReview(new HeldAiReviewSummary(HeldAiReviewSummary.RiskLevelEnum.fromValue(row.riskLevel()),
                        HeldAiReviewSummary.RecommendationEnum.fromValue(row.recommendation()), row.reviewUpdatedAt()));
            }
            return item;
        }).toList();
        var list = new HeldTransferList(items);
        list.setNextBeforeId(page.nextBeforeId());
        return ResponseEntity.ok(list);
    }

    @Override
    @PreAuthorize("hasAnyRole('ADMIN', 'AI_REVIEWER')")
    public ResponseEntity<HeldReviewContext> getHeldReviewContext(Long id) {
        var held = reviews.requireTransaction(id);
        return ResponseEntity.ok(new HeldReviewContext(convert(held), reviews.customerStats(held)));
    }

    @Override
    @PreAuthorize("hasRole('AI_REVIEWER')")
    public ResponseEntity<HeldAiReview> putHeldAiReview(Long id, HeldAiReviewRequest heldAiReviewRequest) {
        return ResponseEntity.ok(reviews.upsert(id, heldAiReviewRequest));
    }

    @Override
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<HeldAiReview> getHeldAiReview(Long id) {
        return ResponseEntity.ok(reviews.get(id));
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
