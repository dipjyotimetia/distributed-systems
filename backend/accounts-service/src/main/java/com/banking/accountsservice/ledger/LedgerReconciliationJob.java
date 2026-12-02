package com.banking.accountsservice.ledger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodic reconciliation. Off unless {@code ledger.reconciliation.enabled=true}. */
@Component
@ConditionalOnProperty(prefix = "ledger.reconciliation", name = "enabled", havingValue = "true")
public class LedgerReconciliationJob {
    private static final Logger log = LoggerFactory.getLogger(LedgerReconciliationJob.class);
    private final LedgerReconciliation reconciliation;

    public LedgerReconciliationJob(LedgerReconciliation reconciliation) {
        this.reconciliation = reconciliation;
    }

    @Scheduled(fixedDelayString = "${ledger.reconciliation.interval:PT15M}",
            initialDelayString = "${ledger.reconciliation.initial-delay:PT1M}")
    public void run() {
        try {
            reconciliation.check();
        } catch (RuntimeException failure) {
            log.error("Ledger reconciliation could not run", failure);
        }
    }
}
