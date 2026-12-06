package com.banking.payments.settlement;

import com.banking.payments.clearing.ClearingRecord;
import com.banking.payments.clearing.SettlementFile;
import com.banking.payments.iso20022.Camt053;
import com.banking.payments.sftp.SftpOutboundSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
@Profile("clearing")
public class SettlementExport {
    private static final Logger LOG = LoggerFactory.getLogger(SettlementExport.class);
    private static final Pattern DIRECTORY = Pattern.compile("[A-Za-z0-9._-]+");
    private static final int MAX_DELIVERIES_PER_CYCLE = 10;

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final BusinessDay calendar;
    private final SettlementObjects objects;
    private final SftpOutboundSender sftp;
    private final String statementDir;
    private final String settlementDir;
    private final String statementAccount;
    private final boolean exportStatement;
    private final boolean exportSettlement;

    public SettlementExport(JdbcTemplate db, TransactionTemplate transaction, BusinessDay calendar, SettlementObjects objects) {
        this(db, transaction, calendar, objects, (SftpOutboundSender) null, "inbox", "settlement", "062000-000001", "camt053,settlement");
    }

    /**
     * With SFTP enabled the export is also delivered as a camt.053 statement (into the statement directory,
     * which the payments reconciliation polls) and/or as the fixed-width settlement file, per
     * {@code SFTP_EXPORT_FORMATS}. S3 stays the system of record.
     */
    @Autowired
    public SettlementExport(JdbcTemplate db, TransactionTemplate transaction, BusinessDay calendar, SettlementObjects objects,
                            ObjectProvider<SftpOutboundSender> sftp,
                            @Value("${SFTP_INBOX_DIR:inbox}") String statementDir,
                            @Value("${SFTP_SETTLEMENT_DIR:settlement}") String settlementDir,
                            @Value("${SFTP_STATEMENT_ACCOUNT:062000-000001}") String statementAccount,
                            @Value("${SFTP_EXPORT_FORMATS:camt053,settlement}") String formats) {
        this(db, transaction, calendar, objects, sftp.getIfAvailable(), statementDir, settlementDir, statementAccount, formats);
    }

    private SettlementExport(JdbcTemplate db, TransactionTemplate transaction, BusinessDay calendar, SettlementObjects objects,
                             SftpOutboundSender sftp, String statementDir, String settlementDir, String statementAccount,
                             String formats) {
        this.db = db;
        this.transaction = transaction;
        this.calendar = calendar;
        this.objects = objects;
        this.sftp = sftp;
        if (!DIRECTORY.matcher(statementDir).matches() || !DIRECTORY.matcher(settlementDir).matches()
                || !statementAccount.matches("[0-9A-Za-z-]{1,34}")) {
            throw new IllegalArgumentException("Invalid SFTP export configuration");
        }
        this.statementDir = statementDir;
        this.settlementDir = settlementDir;
        this.statementAccount = statementAccount;
        var selected = java.util.Arrays.stream(formats.toLowerCase(Locale.ROOT).split(",")).map(String::trim).toList();
        if (!java.util.Set.of("camt053", "settlement").containsAll(selected)) {
            throw new IllegalArgumentException("SFTP_EXPORT_FORMATS accepts camt053 and settlement");
        }
        this.exportStatement = selected.contains("camt053");
        this.exportSettlement = selected.contains("settlement");
    }

    @Scheduled(fixedDelayString = "${CLEARING_EXPORT_INTERVAL:30000}")
    public void export() {
        transaction.executeWithoutResult(status -> prepare());
        transaction.executeWithoutResult(status -> upload());
        if (sftp != null) {
            deliverPending();
            try {
                int acknowledged = sftp.collectAcknowledgements(100);
                if (acknowledged > 0) LOG.info("Collected {} SFTP acknowledgement(s)", acknowledged);
            } catch (IOException failure) {
                LOG.warn("SFTP acknowledgements will be collected on the next run: {}", failure.toString());
            }
        }
    }

    private void prepare() {
        // The simulator takes this lock before assigning due_at to a settlement.
        db.execute("SELECT pg_advisory_xact_lock(351082216)");
        Instant now = db.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        LocalDate latest = calendar.latestClosed(now);
        LocalDate last = db.queryForObject("SELECT max(business_date) FROM clearing.settlement_export", LocalDate.class);
        LocalDate date = last == null ? firstDay(latest) : calendar.next(last);
        if (date.isAfter(latest)) return;
        // A business day's window opens at the previous export's cutoff, so settlements after Friday's
        // cutoff or at the weekend land in Monday's file (and a legacy weekend export is never repeated).
        Instant from = calendar.end(last == null ? calendar.previous(date) : last);

        var records = db.query("""
                SELECT i.payment_id, i.amount_minor, i.reference
                FROM clearing.reply r JOIN clearing.instruction i USING (payment_id)
                WHERE r.kind = 'SETTLED' AND r.due_at >= ? AND r.due_at < ?
                ORDER BY r.due_at, i.payment_id LIMIT ?
                """, (row, index) -> new ClearingRecord(ClearingRecord.Kind.SETTLED, row.getObject("payment_id", UUID.class),
                row.getLong("amount_minor"), row.getString("reference")), at(from),
                at(calendar.end(date)), SettlementFile.MAX_RECORDS + 1);
        int sequence = db.queryForObject("SELECT nextval('clearing.settlement_sequence')", Integer.class);
        var file = new SettlementFile(date, sequence, records);
        db.update("INSERT INTO clearing.settlement_export(business_date, sequence, payload, sftp_status) VALUES (?, ?, ?, ?)",
                date, sequence, file.encode(), sftp == null ? "SKIPPED" : "PENDING");
    }

    private LocalDate firstDay(LocalDate latest) {
        OffsetDateTime earliest = db.queryForObject("SELECT min(due_at) FROM clearing.reply WHERE kind = 'SETTLED'",
                OffsetDateTime.class);
        if (earliest == null) return latest;
        LocalDate oldest = calendar.settlementDate(earliest.toInstant());
        return oldest.isBefore(latest) ? oldest : latest;
    }

    private void upload() {
        var pending = db.query("""
                SELECT business_date, payload FROM clearing.settlement_export WHERE uploaded_at IS NULL
                ORDER BY business_date LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (row, index) -> new Export(row.getObject("business_date", LocalDate.class), row.getBytes("payload")));
        if (pending.isEmpty()) return;
        Export export = pending.getFirst();
        objects.put(export.date(), export.payload());
        db.update("UPDATE clearing.settlement_export SET uploaded_at = clock_timestamp() WHERE business_date = ?", export.date());
    }

    /**
     * Delivers exports that are already in S3 and still pending on SFTP, oldest first. SFTP has its own status, so
     * an SFTP outage never delays S3 progress; the first failure ends the cycle (order is kept) and the next
     * cycle retries. Re-sending is safe: the ledger and the remote name make a repeat a no-op.
     */
    private void deliverPending() {
        for (int delivered = 0; delivered < MAX_DELIVERIES_PER_CYCLE; delivered++) {
            try {
                if (!Boolean.TRUE.equals(transaction.execute(status -> deliverOldest()))) return;
            } catch (RuntimeException failure) {
                LOG.warn("SFTP delivery of the settlement export will be retried on the next run: {}", failure.toString());
                return;
            }
        }
    }

    private boolean deliverOldest() {
        var pending = db.query("""
                SELECT business_date, payload FROM clearing.settlement_export
                WHERE sftp_status = 'PENDING' AND uploaded_at IS NOT NULL
                ORDER BY business_date LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (row, index) -> new Export(row.getObject("business_date", LocalDate.class), row.getBytes("payload")));
        if (pending.isEmpty()) return false;
        Export export = pending.getFirst();
        deliver(export);
        db.update("UPDATE clearing.settlement_export SET sftp_status = 'DELIVERED' WHERE business_date = ?", export.date());
        return true;
    }

    private void deliver(Export export) {
        SettlementFile file = SettlementFile.decode(export.payload());
        String stem = "%s-%s".formatted(export.date().toString().replace("-", ""), "%06d".formatted(file.sequence()));
        try {
            if (exportStatement) {
                // Created-at is the close of the business date so a retry regenerates identical bytes.
                sftp.send(statementDir, "camt053-" + stem + ".xml",
                        Camt053.build(file, calendar.end(export.date()), statementAccount));
            }
            // The fixed-width file has no acknowledgement, so it is recorded as delivered, not as awaiting one.
            if (exportSettlement) sftp.sendWithoutAck(settlementDir, "settlement-" + stem + ".dat", export.payload());
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private record Export(LocalDate date, byte[] payload) {}
}
