package com.banking.accountsservice.ledger;

import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.repository.AccountRepository;
import com.banking.accountsservice.service.MovementReservations;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * End-of-day close for one business date: interest accrual, month-end interest posting and maintenance fee,
 * and the balance snapshot. See docs/general-ledger.md.
 *
 * <p>Restartable by design. A run row per date is claimed with a lease; a completed date is a no-op; a
 * crashed run (lease expired, or FAILED) is resumed by walking all accounts again. Each account is processed
 * in its own transaction, and every step is guarded by a natural key (accrual and snapshot primary keys,
 * deterministic posting operation ids), so repeating an account never double-posts.
 */
@Service
public class EodService {
    private static final Logger log = LoggerFactory.getLogger(EodService.class);
    private static final int PAGE = 200;

    public record Run(LocalDate businessDate, String status, int accountsProcessed, OffsetDateTime startedAt,
                      OffsetDateTime completedAt, String error, boolean alreadyCompleted) {
        Run asAlreadyCompleted() {
            return new Run(businessDate, status, accountsProcessed, startedAt, completedAt, error, true);
        }
    }

    /** Another worker holds an unexpired claim on the date. */
    public static class RunInProgressException extends RuntimeException {
        public RunInProgressException(LocalDate date) {
            super("End-of-day run for " + date + " is in progress");
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AccountRepository accounts;
    private final MovementReservations reservations;
    private final BusinessCalendar calendar;
    private final EodProperties properties;
    private final Clock clock;

    public EodService(JdbcTemplate jdbc, PlatformTransactionManager transactions, AccountRepository accounts,
                      MovementReservations reservations, BusinessCalendar calendar, EodProperties properties,
                      Clock ledgerClock) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.accounts = accounts;
        this.reservations = reservations;
        this.calendar = calendar;
        this.properties = properties;
        this.clock = ledgerClock;
    }

    /** Closes every business day that is still open up to and including today (or the latest business day). */
    public List<Run> closePending() {
        LocalDate target = calendar.onOrBefore(LocalDate.now(clock));
        LocalDate lastCompleted = jdbc.queryForObject(
                "SELECT MAX(business_date) FROM accounts_service.eod_runs WHERE status = 'COMPLETED'", LocalDate.class);
        LocalDate start = lastCompleted == null ? target : calendar.nextBusinessDay(lastCompleted);
        var dates = new ArrayList<>(jdbc.queryForList("""
                SELECT business_date FROM accounts_service.eod_runs
                WHERE status <> 'COMPLETED' AND business_date < ? ORDER BY business_date
                """, LocalDate.class, start));
        for (LocalDate day = start; !day.isAfter(target) && dates.size() < 366; day = calendar.nextBusinessDay(day)) {
            dates.add(day);
        }
        var runs = new ArrayList<Run>();
        for (LocalDate date : dates) {
            runs.add(closeBusinessDate(date));
        }
        return runs;
    }

    public Run closeBusinessDate(LocalDate date) {
        if (!calendar.isBusinessDay(date)) {
            throw new IllegalArgumentException(date + " is not a business day");
        }
        if (date.isAfter(LocalDate.now(clock))) {
            throw new IllegalArgumentException("Cannot close the future business date " + date);
        }
        UUID token = UUID.randomUUID();
        if (!claim(date, token)) {
            Run existing = find(date).orElseThrow();
            if ("COMPLETED".equals(existing.status())) {
                return existing.asAlreadyCompleted();
            }
            throw new RunInProgressException(date);
        }
        try {
            int processed = process(date, token);
            jdbc.update("""
                    UPDATE accounts_service.eod_runs
                    SET status = 'COMPLETED', completed_at = ?, accounts_processed = ?, claimed_until = NULL, error = NULL
                    WHERE business_date = ? AND claim_token = ?
                    """, now(), processed, date, token);
            log.info("End-of-day close for {} completed ({} accounts)", date, processed);
        } catch (RuntimeException failure) {
            String message = String.valueOf(failure.getMessage());
            jdbc.update("""
                    UPDATE accounts_service.eod_runs SET status = 'FAILED', claimed_until = NULL, error = ?
                    WHERE business_date = ? AND claim_token = ?
                    """, message.substring(0, Math.min(500, message.length())), date, token);
            log.error("End-of-day close for {} failed; it will resume on the next run", date, failure);
            throw failure;
        }
        return find(date).orElseThrow();
    }

    public java.util.Optional<Run> find(LocalDate date) {
        return jdbc.query("""
                SELECT business_date, status, accounts_processed, started_at, completed_at, error
                FROM accounts_service.eod_runs WHERE business_date = ?
                """, (rs, row) -> new Run(rs.getObject("business_date", LocalDate.class), rs.getString("status"),
                rs.getInt("accounts_processed"), rs.getObject("started_at", OffsetDateTime.class),
                rs.getObject("completed_at", OffsetDateTime.class), rs.getString("error"), false), date)
                .stream().findFirst();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }

    /** Claims the run for this worker. False when the date is completed or another live claim holds it. */
    private boolean claim(LocalDate date, UUID token) {
        OffsetDateTime now = now();
        OffsetDateTime until = now.plusSeconds(properties.leaseSeconds());
        try {
            int inserted = jdbc.update("""
                    INSERT INTO accounts_service.eod_runs (business_date, status, claim_token, claimed_until, started_at)
                    SELECT ?, 'RUNNING', ?, ?, ?
                    WHERE NOT EXISTS (SELECT 1 FROM accounts_service.eod_runs WHERE business_date = ?)
                    """, date, token, until, now, date);
            if (inserted == 1) {
                return true;
            }
        } catch (DuplicateKeyException raced) {
            // Another worker inserted first; fall through to the takeover attempt.
        }
        return jdbc.update("""
                UPDATE accounts_service.eod_runs
                SET status = 'RUNNING', claim_token = ?, claimed_until = ?, error = NULL
                WHERE business_date = ? AND status <> 'COMPLETED' AND (claimed_until IS NULL OR claimed_until < ?)
                """, token, until, date, now) == 1;
    }

    private int process(LocalDate date, UUID token) {
        boolean monthEnd = calendar.isMonthEnd(date);
        int days = calendar.daysCovered(date);
        int processed = 0;
        long after = 0;
        while (true) {
            List<Long> ids = jdbc.queryForList("""
                    SELECT id FROM accounts_service.accounts
                    WHERE id > ? AND CAST(created_at AS DATE) <= ? ORDER BY id LIMIT ?
                    """, Long.class, after, date, PAGE);
            if (ids.isEmpty()) {
                return processed;
            }
            for (long id : ids) {
                tx.executeWithoutResult(status -> processAccount(id, date, days, monthEnd));
                processed++;
            }
            after = ids.get(ids.size() - 1);
            int renewed = jdbc.update("""
                    UPDATE accounts_service.eod_runs SET claimed_until = ?, accounts_processed = ?
                    WHERE business_date = ? AND claim_token = ?
                    """, now().plusSeconds(properties.leaseSeconds()), processed, date, token);
            if (renewed != 1) {
                throw new RunInProgressException(date);
            }
        }
    }

    private void processAccount(long id, LocalDate date, int days, boolean monthEnd) {
        Account account = accounts.findByIdForUpdate(id).orElse(null);
        if (account == null) {
            return;
        }
        boolean active = account.getStatus() == Account.Status.ACTIVE;
        BigDecimal rate = properties.interestRate(account.getAccountType());
        if (active && rate.signum() > 0 && account.getBalance().signum() > 0) {
            accrue(account, date, days, rate);
        }
        if (monthEnd && active) {
            postInterest(account, date);
            chargeMonthlyFee(account, date);
        }
        snapshot(account, date);
    }

    private void accrue(Account account, LocalDate date, int days, BigDecimal rate) {
        BigDecimal amount = InterestCalculator.accrue(account.getBalance(), rate, days);
        jdbc.update("""
                INSERT INTO accounts_service.interest_accruals (account_id, business_date, days, principal, annual_rate, amount)
                SELECT ?, ?, ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?)
                """, account.getId(), date, days, account.getBalance(), rate, amount, account.getId(), date);
    }

    /** Posts all unposted accruals as one rounded interest credit. Sub-cent totals roll forward unposted. */
    private void postInterest(Account account, LocalDate date) {
        BigDecimal accrued = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0) FROM accounts_service.interest_accruals
                WHERE account_id = ? AND posted_entry_id IS NULL AND business_date <= ?
                """, BigDecimal.class, account.getId(), date);
        BigDecimal interest = InterestCalculator.toMoney(accrued);
        if (interest.signum() <= 0) {
            return;
        }
        UUID operation = operation("interest", account.getId(), date.toString());
        long entry = reservations.applySystemPosting(account, operation, interest, "INTEREST",
                GlAccount.INTEREST_EXPENSE, date, "Interest to " + date);
        jdbc.update("""
                UPDATE accounts_service.interest_accruals SET posted_entry_id = ?
                WHERE account_id = ? AND posted_entry_id IS NULL AND business_date <= ?
                """, entry, account.getId(), date);
    }

    /** Charges the monthly fee once per calendar month, never taking more than the available balance. */
    private void chargeMonthlyFee(Account account, LocalDate date) {
        BigDecimal fee = properties.monthlyFee(account.getAccountType()).setScale(2, RoundingMode.HALF_EVEN);
        if (fee.signum() <= 0) {
            return;
        }
        UUID operation = operation("fee", account.getId(), YearMonth.from(date).toString());
        Integer charged = jdbc.queryForObject("""
                SELECT COUNT(*) FROM accounts_service.account_postings WHERE account_id = ? AND operation_id = ?
                """, Integer.class, account.getId(), operation);
        if (charged != null && charged > 0) {
            return;
        }
        BigDecimal available = account.getBalance().subtract(reservations.held(account.getId()));
        BigDecimal amount = fee.min(available);
        if (amount.signum() <= 0) {
            return;
        }
        reservations.applySystemPosting(account, operation, amount.negate(), "MAINT_FEE", GlAccount.FEE_INCOME,
                date, "Monthly maintenance fee " + YearMonth.from(date));
    }

    private void snapshot(Account account, LocalDate date) {
        jdbc.update("""
                INSERT INTO accounts_service.account_eod_snapshots
                    (account_id, business_date, account_type, status, currency, balance, held)
                SELECT ?, ?, ?, ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?)
                """, account.getId(), date, account.getAccountType(), account.getStatus().name(), account.getCurrency(),
                account.getBalance(), reservations.held(account.getId()), account.getId(), date);
    }

    private static UUID operation(String kind, long accountId, String period) {
        return UUID.nameUUIDFromBytes((kind + ":" + accountId + ":" + period).getBytes(StandardCharsets.UTF_8));
    }
}
