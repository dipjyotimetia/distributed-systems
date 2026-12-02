package com.banking.transactionsservice.service;

import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.entity.Transaction.TransactionStatus;
import com.banking.transactionsservice.repository.TransactionRepository;
import io.opentelemetry.api.metrics.DoubleHistogram;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;

/**
 * HELD transfers: large transfers recorded without touching the ledger until an operator releases
 * them. Nothing is reserved while held, so a HELD row has no ledger or recovery state. Release
 * claims the row atomically (HELD to PENDING) and then runs the ordinary movement, which re-checks
 * the customer's limits at that moment.
 */
@Service
public class TransferHoldService {
    private static final Logger logger = LoggerFactory.getLogger(TransferHoldService.class);

    private final TransactionRepository transactions;
    private final MovementCoordinator coordinator;
    private final PaymentComplianceService compliance;
    private final DoubleHistogram transferAmountHistogram;

    public TransferHoldService(TransactionRepository transactions, MovementCoordinator coordinator,
                               PaymentComplianceService compliance, DoubleHistogram transferAmountHistogram) {
        this.transactions = transactions;
        this.coordinator = coordinator;
        this.compliance = compliance;
        this.transferAmountHistogram = transferAmountHistogram;
    }

    public Transaction hold(Transaction draft) {
        draft.setStatus(TransactionStatus.HELD);
        return transactions.saveAndFlush(draft);
    }

    public Transaction release(long id) {
        Transaction held = require(id);
        if (held.getStatus() != TransactionStatus.HELD
                || transactions.transition(id, TransactionStatus.HELD, TransactionStatus.PENDING, null) != 1) {
            throw notHeld();
        }
        Transaction claimed = require(id);
        Transaction settled;
        try {
            settled = coordinator.execute(claimed);
        } catch (RuntimeException failure) {
            // A definite rejection (limit, funds, ledger) leaves the transfer HELD so the operator can
            // retry or reject it. A 503 means the outcome needs reconciliation: leave it for recovery.
            boolean unresolved = failure instanceof ResponseStatusException status
                    && status.getStatusCode().value() == HttpStatus.SERVICE_UNAVAILABLE.value();
            if (!unresolved) {
                transactions.transition(id, TransactionStatus.PENDING, TransactionStatus.HELD, null);
            }
            throw failure;
        }
        transferAmountHistogram.record(settled.getAmount().doubleValue());
        compliance.fanOutPaymentAndCompliance(settled.getId(), "TRANSFER", settled.getAmount().doubleValue());
        logger.info("Released held transfer {}", id);
        return settled;
    }

    public Transaction reject(long id) {
        require(id);
        if (transactions.transition(id, TransactionStatus.HELD, TransactionStatus.CANCELLED, LocalDateTime.now()) != 1) {
            throw notHeld();
        }
        logger.info("Rejected held transfer {}", id);
        return require(id);
    }

    private Transaction require(long id) {
        return transactions.findById(id)
                .orElseThrow(() -> new CodedProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Transaction not found"));
    }

    private static CodedProblemException notHeld() {
        return new CodedProblemException(HttpStatus.CONFLICT, "NOT_HELD", "Transaction is not in HELD state");
    }
}
