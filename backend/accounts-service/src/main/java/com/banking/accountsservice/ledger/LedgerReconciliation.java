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

    public Result check() {
        List<Drift> drifts = jdbc.query("""
                SELECT a.id, a.currency, a.balance, COALESCE(j.net, 0) AS journal_balance
                FROM accounts_service.accounts a
                LEFT JOIN (
                    SELECT customer_account_id, SUM(CASE side WHEN 'C' THEN amount ELSE -amount END) AS net
                    FROM accounts_service.journal_lines WHERE customer_account_id IS NOT NULL
                    GROUP BY customer_account_id
                ) j ON j.customer_account_id = a.id
                WHERE a.balance <> COALESCE(j.net, 0)
                ORDER BY a.id
                LIMIT ?
                """, (rs, row) -> new Drift(rs.getLong("id"), rs.getString("currency"), rs.getBigDecimal("balance"),
                rs.getBigDecimal("journal_balance")), REPORT_LIMIT);
        Long driftCount = drifts.size() < REPORT_LIMIT ? Long.valueOf(drifts.size()) : jdbc.queryForObject("""
                SELECT COUNT(*) FROM accounts_service.accounts a
                WHERE a.balance <> COALESCE((SELECT SUM(CASE l.side WHEN 'C' THEN l.amount ELSE -l.amount END)
                    FROM accounts_service.journal_lines l WHERE l.customer_account_id = a.id), 0)
                """, Long.class);
        List<TrialBalanceBreak> breaks = jdbc.query("""
                SELECT currency, SUM(CASE side WHEN 'D' THEN amount ELSE -amount END) AS net
                FROM accounts_service.journal_lines GROUP BY currency
                HAVING SUM(CASE side WHEN 'D' THEN amount ELSE -amount END) <> 0
                """, (rs, row) -> new TrialBalanceBreak(rs.getString("currency"), rs.getBigDecimal("net")));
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

    public Result lastResult() {
        return last.get();
    }
}
