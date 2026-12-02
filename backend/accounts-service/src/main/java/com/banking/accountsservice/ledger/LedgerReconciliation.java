package com.banking.accountsservice.ledger;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Compares the mutable balance column with the journal. For every account, the sum of its customer journal
 * lines (credits minus debits) must equal {@code accounts.balance}; across the ledger, debits must equal
 * credits per currency. The comparison is one SQL statement, so it reads a consistent snapshot even while
 * movements are committing.
 *
 * <p>Metrics: {@code ledger.reconciliation.drift.accounts}, {@code ledger.reconciliation.trial_balance.breaks},
 * {@code ledger.reconciliation.last.run.epoch.seconds}. Drift is also logged at ERROR.
 */
@Service
public class LedgerReconciliation {
    private static final Logger log = LoggerFactory.getLogger(LedgerReconciliation.class);
    private static final int REPORT_LIMIT = 100;

    public record Drift(long accountId, String currency, BigDecimal balance, BigDecimal journalBalance) {}

    public record TrialBalanceBreak(String currency, BigDecimal debitsMinusCredits) {}

    public record Result(Instant checkedAt, long accountsChecked, long driftCount, List<Drift> drifts,
                         List<TrialBalanceBreak> trialBalanceBreaks) {
        public boolean consistent() {
            return driftCount == 0 && trialBalanceBreaks.isEmpty();
        }
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final AtomicLong driftAccounts = new AtomicLong();
    private final AtomicLong trialBalanceBreaks = new AtomicLong();
    private final AtomicLong lastRunEpochSeconds = new AtomicLong();
    private final AtomicReference<Result> last = new AtomicReference<>();

    public LedgerReconciliation(JdbcTemplate jdbc, Clock ledgerClock, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.clock = ledgerClock;
        Gauge.builder("ledger.reconciliation.drift.accounts", driftAccounts, AtomicLong::get)
                .description("Accounts whose balance differs from their journal lines at the last check").register(registry);
        Gauge.builder("ledger.reconciliation.trial_balance.breaks", trialBalanceBreaks, AtomicLong::get)
                .description("Currencies whose journal debits differ from credits at the last check").register(registry);
        Gauge.builder("ledger.reconciliation.last.run.epoch.seconds", lastRunEpochSeconds, AtomicLong::get)
                .description("When the reconciliation last ran").register(registry);
    }

    /** Full check: every account against its whole journal history. */
    public Result check() {
        return check(true);
    }

    /**
     * @param full false compares each account's balance with its latest end-of-day snapshot (itself derived
     *             from the journal) plus the journal lines of later business dates, and checks the trial
     *             balance of entries after the newest snapshot only. That avoids re-summing all history;
     *             accounts without a snapshot are summed in full. Damage to older entries is only visible to a
     *             full check.
     */
    public Result check(boolean full) {
        String lines = " FROM accounts_service.journal_lines l JOIN accounts_service.journal_entries e ON e.id = l.entry_id"
                + " WHERE l.customer_account_id = a.id";
        String net = "SUM(CASE l.side WHEN 'C' THEN l.amount ELSE -l.amount END)";
        String latest = "(SELECT MAX(x.business_date) FROM accounts_service.account_eod_snapshots x WHERE x.account_id = a.id)";
        String journal = full
                ? "COALESCE((SELECT " + net + lines + "), 0)"
                : "COALESCE((SELECT x.balance FROM accounts_service.account_eod_snapshots x WHERE x.account_id = a.id"
                  + " AND x.business_date = " + latest + "), 0) + COALESCE((SELECT " + net + lines
                  + " AND e.business_date > COALESCE(" + latest + ", DATE '0001-01-01')), 0)";
        String from = "FROM accounts_service.accounts a";
        List<Drift> drifts = jdbc.query("SELECT a.id, a.currency, a.balance, " + journal + " AS journal_balance " + from
                + " WHERE a.balance <> " + journal + " ORDER BY a.id LIMIT ?",
                (rs, row) -> new Drift(rs.getLong("id"), rs.getString("currency"), rs.getBigDecimal("balance"),
                rs.getBigDecimal("journal_balance")), REPORT_LIMIT);
        Long driftCount = drifts.size() < REPORT_LIMIT ? Long.valueOf(drifts.size())
                : jdbc.queryForObject("SELECT COUNT(*) " + from + " WHERE a.balance <> " + journal, Long.class);
        List<TrialBalanceBreak> breaks = jdbc.query("""
                SELECT l.currency, SUM(CASE l.side WHEN 'D' THEN l.amount ELSE -l.amount END) AS net
                FROM accounts_service.journal_lines l JOIN accounts_service.journal_entries e ON e.id = l.entry_id
                WHERE ? OR e.business_date > COALESCE((SELECT MAX(business_date) FROM accounts_service.account_eod_snapshots),
                                                      DATE '0001-01-01')
                GROUP BY l.currency
                HAVING SUM(CASE l.side WHEN 'D' THEN l.amount ELSE -l.amount END) <> 0
                """, (rs, row) -> new TrialBalanceBreak(rs.getString("currency"), rs.getBigDecimal("net")), full);
        Long checked = jdbc.queryForObject("SELECT COUNT(*) FROM accounts_service.accounts", Long.class);

        var result = new Result(clock.instant(), checked == null ? 0 : checked, driftCount == null ? 0 : driftCount,
                drifts, breaks);
        driftAccounts.set(result.driftCount());
        trialBalanceBreaks.set(breaks.size());
        lastRunEpochSeconds.set(result.checkedAt().getEpochSecond());
        last.set(result);
        if (!result.consistent()) {
            log.error("LEDGER DRIFT: {} account(s) differ from their journal lines, {} currency trial balance break(s); first drifts: {}",
                    result.driftCount(), breaks.size(), drifts.stream().limit(10).toList());
        }
        return result;
    }

    /**
     * Takes the single-instance lease for {@code duration}: true for exactly one caller across replicas until
     * the lease lapses. Scheduled checks use it; the admin endpoint does not.
     */
    public boolean tryAcquireLease(java.time.Duration duration) {
        var now = java.time.OffsetDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
        return jdbc.update("""
                UPDATE accounts_service.reconciliation_lease SET claim_token = ?, claimed_until = ?
                WHERE singleton = TRUE AND (claimed_until IS NULL OR claimed_until < ?)
                """, java.util.UUID.randomUUID(), now.plus(duration), now) == 1;
    }

    public Result lastResult() {
        return last.get();
    }
}
