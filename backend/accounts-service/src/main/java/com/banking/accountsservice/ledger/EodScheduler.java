package com.banking.accountsservice.ledger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Scheduled end-of-day close. Off unless {@code ledger.eod.enabled=true}; replicas race safely on the run claim. */
@Component
@ConditionalOnProperty(prefix = "ledger.eod", name = "enabled", havingValue = "true")
public class EodScheduler {
    private static final Logger log = LoggerFactory.getLogger(EodScheduler.class);
    private final EodService eod;

    public EodScheduler(EodService eod) {
        this.eod = eod;
    }

    @Scheduled(cron = "${ledger.eod.cron:0 30 23 * * *}", zone = "${ledger.eod.zone:UTC}")
    public void closeDay() {
        try {
            eod.closePending().forEach(run -> log.info("EOD {} {}", run.businessDate(), run.status()));
        } catch (EodService.RunInProgressException inProgress) {
            log.info("Skipping scheduled EOD close: {}", inProgress.getMessage());
        } catch (RuntimeException failure) {
            log.error("Scheduled EOD close failed", failure);
        }
    }
}
