package com.banking.payments.settlement;

import com.banking.payments.sftp.Camt053StatementHandler;
import com.banking.payments.sftp.SftpInboundProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;

@Component
@Profile("reconciliation")
public class ReconciliationJob {
    private static final Logger LOG = LoggerFactory.getLogger(ReconciliationJob.class);
    private final JdbcTemplate db;
    private final BusinessDay calendar;
    private final SettlementObjects objects;
    private final Reconciliation reconciliation;
    private final String explicitDate;
    private final String firstDate;
    private final boolean camtFromSftp;
    private final ObjectProvider<SftpInboundProcessor> sftp;
    private final ObjectProvider<Camt053StatementHandler> statements;

    public ReconciliationJob(JdbcTemplate db, BusinessDay calendar, SettlementObjects objects,
                             Reconciliation reconciliation, @Value("${SETTLEMENT_BUSINESS_DATE:}") String explicitDate,
                             @Value("${SETTLEMENT_FIRST_DATE:}") String firstDate,
                             @Value("${RECONCILIATION_SOURCE:settlement-file}") String source,
                             ObjectProvider<SftpInboundProcessor> sftp,
                             ObjectProvider<Camt053StatementHandler> statements) {
        this.camtFromSftp = switch (source.trim().toLowerCase(Locale.ROOT)) {
            case "settlement-file" -> false;
            case "camt053-sftp" -> true;
            default -> throw new IllegalArgumentException("RECONCILIATION_SOURCE must be settlement-file or camt053-sftp");
        };
        this.sftp = sftp;
        this.statements = statements;
        this.db = db;
        this.calendar = calendar;
        this.objects = objects;
        this.reconciliation = reconciliation;
        this.explicitDate = explicitDate;
        this.firstDate = firstDate;
    }

    public void run() {
        if (camtFromSftp) {
            runCamt053FromSftp();
            return;
        }
        LocalDate latest = calendar.latestClosed(Instant.now());
        if (!explicitDate.isBlank()) {
            LocalDate date = LocalDate.parse(explicitDate);
            if (date.isAfter(latest)) throw new IllegalArgumentException("Business date has not closed");
            reconcile(date);
            return;
        }
        reconciliation.recordLateDiscrepancies();
        LocalDate last = db.queryForObject("SELECT max(business_date) FROM payments.reconciliation_run", LocalDate.class);
        LocalDate start = last == null ? (firstDate.isBlank() ? latest : LocalDate.parse(firstDate)) : calendar.next(last);
        for (LocalDate date = start; !date.isAfter(latest); date = calendar.next(date)) {
            // Weekends are not business dates: nothing settles on them (see BusinessDay).
            if (BusinessDay.isBusinessDay(date)) reconcile(date);
        }
    }

    /**
     * Statements arrive when the bank sends them, so there is no date to walk: whatever complete camt.053
     * files are in the inbox are reconciled, each at most once.
     */
    private void runCamt053FromSftp() {
        var processor = sftp.getIfAvailable();
        var handler = statements.getIfAvailable();
        if (processor == null || handler == null) {
            throw new IllegalStateException("RECONCILIATION_SOURCE=camt053-sftp requires SFTP_ENABLED=true");
        }
        try {
            var summary = processor.poll(handler);
            LOG.info("camt.053 poll finished: {}", summary);
            if (summary.rejected() > 0) LOG.warn("{} camt.053 file(s) were rejected and moved to the error directory", summary.rejected());
            reconciliation.recordLateDiscrepancies();
            if (summary.failed() > 0) throw new IllegalStateException(summary.failed() + " camt.053 file(s) failed and will be retried");
        } catch (IOException failure) {
            throw new IllegalStateException("SFTP poll failed", failure);
        }
    }

    private void reconcile(LocalDate date) {
        byte[] bytes = objects.get(date).orElseThrow(() -> new IllegalStateException("Settlement file unavailable for " + date));
        reconciliation.run(date, bytes);
    }
}
