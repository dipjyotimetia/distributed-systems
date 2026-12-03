package com.banking.accountsservice.ledger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Periodic reconciliation. Off unless {@code ledger.reconciliation.enabled=true}. Only one replica runs each
 * interval (a lease row), and most runs are incremental from the EOD snapshots; every
 * {@code full-every}-th run on a replica re-sums the whole journal.
 */
@Component
@ConditionalOnProperty(prefix = "ledger.reconciliation", name = "enabled", havingValue = "true")
public class LedgerReconciliationJob {
    private static final Logger log = LoggerFactory.getLogger(LedgerReconciliationJob.class);
    private final LedgerReconciliation reconciliation;
    private final Duration lease;
    private final int fullEvery;
    private int runs;

    public LedgerReconciliationJob(LedgerReconciliation reconciliation,
                                   @Value("${ledger.reconciliation.interval:PT15M}") Duration interval,
                                   @Value("${ledger.reconciliation.full-every:96}") int fullEvery) {
        this.reconciliation = reconciliation;
        this.lease = interval.multipliedBy(9).dividedBy(10);
        this.fullEvery = Math.max(1, fullEvery);
    }

    @Scheduled(fixedDelayString = "${ledger.reconciliation.interval:PT15M}",
            initialDelayString = "${ledger.reconciliation.initial-delay:PT1M}")
    public void run() {
        try {
            if (!reconciliation.tryAcquireLease(lease)) {
                return; // another replica owns this interval
            }
            reconciliation.check(runs++ % fullEvery == 0);
        } catch (RuntimeException failure) {
            log.error("Ledger reconciliation could not run", failure);
        }
    }
}
