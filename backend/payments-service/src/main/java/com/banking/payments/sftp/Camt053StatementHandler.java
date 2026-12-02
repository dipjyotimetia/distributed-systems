package com.banking.payments.sftp;

import com.banking.payments.iso20022.Camt053;
import com.banking.payments.settlement.BusinessDay;
import com.banking.payments.settlement.Reconciliation;

import java.time.Clock;

/**
 * Feeds camt.053 statements from the SFTP inbox into {@link Reconciliation}. A statement for a business date
 * that has not closed yet is deferred (left in the inbox) rather than reconciled early.
 */
public final class Camt053StatementHandler implements SftpInboundProcessor.InboundHandler {
    private final Reconciliation reconciliation;
    private final BusinessDay calendar;
    private final Clock clock;

    public Camt053StatementHandler(Reconciliation reconciliation, BusinessDay calendar, Clock clock) {
        this.reconciliation = reconciliation;
        this.calendar = calendar;
        this.clock = clock;
    }

    @Override
    public Disposition handle(String filename, byte[] content) {
        if (!filename.endsWith(".xml")) throw new Rejected("Only camt.053 .xml statements are accepted in the inbox", null);
        Camt053.Statement statement = Camt053.parse(content);
        if (statement.businessDate().isAfter(calendar.latestClosed(clock.instant()))) return Disposition.DEFER;
        try {
            reconciliation.runCamt053(statement, content);
        } catch (Reconciliation.EvidenceChanged changed) {
            throw new Rejected("A different statement was already reconciled for " + statement.businessDate(), changed);
        }
        return Disposition.PROCESSED;
    }
}
