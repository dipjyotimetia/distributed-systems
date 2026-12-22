package com.banking.accountsservice.ledger;

import com.banking.accountsservice.creditcard.CreditCardCycle;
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
import java.util.Optional;
import java.util.UUID;

/**
 * End-of-day close for one business date: interest accrual, month-end interest posting and maintenance fee,
 * and the balance snapshot. See docs/general-ledger.md.
 *
 * <p>Balances are as of the date's cutoff, not live: the principal for accrual and the snapshot balance are
 * the sum of customer journal lines whose entry belongs to a business date up to and including the date being
 * closed. Entries posted after the cutoff are stamped with a later business date (see
 * {@link BusinessCalendar#openBusinessDate}), so a catch-up over several missed days accrues each day on its
 * own historical balance. A date cannot be closed before its cutoff.
 *
 * <p>Restartable by design. A run row per date is claimed with a lease; a completed date is a no-op; a
 * crashed run (lease expired, or FAILED) is resumed by walking all accounts again. Each account is processed
 * in its own transaction, and every step is guarded by a natural key, so repeating an account never
 * double-posts. An account that fails is recorded in {@code eod_exceptions} and the run carries on; it ends
 * COMPLETED_WITH_EXCEPTIONS and the next run of that date retries only what is left to do.
 */
@Service
public class EodService {
    private static final Logger log = LoggerFactory.getLogger(EodService.class);
    private static final int PAGE = 200;
    static final String COMPLETED = "COMPLETED";
    static final String WITH_EXCEPTIONS = "COMPLETED_WITH_EXCEPTIONS";

    public record Run(LocalDate businessDate, String status, int accountsProcessed, int exceptions,
                      OffsetDateTime startedAt, OffsetDateTime completedAt, String error, boolean alreadyCompleted) {
        Run asAlreadyCompleted() {
            return new Run(businessDate, status, accountsProcessed, exceptions, startedAt, completedAt, error, true);
        }
    }

    /** Another worker holds an unexpired claim on the date. */
    public static class RunInProgressException extends RuntimeException {
        public RunInProgressException(LocalDate date) {
            super("End-of-day run for " + date + " is in progress");
        }
    }

    /** The date's cutoff has not passed yet. */
    public static class TooEarlyException extends RuntimeException {
        public TooEarlyException(LocalDate date) {
            super("Business date " + date + " cannot be closed before its cutoff");
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AccountRepository accounts;
    private final MovementReservations reservations;
    private final BusinessCalendar calendar;
    private final EodProperties properties;
    private final Clock clock;
    private final CreditCardCycle creditCards;

    public EodService(JdbcTemplate jdbc, PlatformTransactionManager transactions, AccountRepository accounts,
                      MovementReservations reservations, BusinessCalendar calendar, EodProperties properties,
                      Clock ledgerClock, CreditCardCycle creditCards) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.accounts = accounts;
        this.reservations = reservations;
        this.calendar = calendar;
        this.properties = properties;
        this.clock = ledgerClock;
        this.creditCards = creditCards;
    }

    /** Closes every business day that is still open and past its cutoff, oldest first. */
    public List<Run> closePending() {
        LocalDate target = calendar.latestClosable(clock.instant());
        LocalDate lastClosed = jdbc.queryForObject("""
                SELECT MAX(business_date) FROM accounts_service.eod_runs WHERE status IN ('COMPLETED', 'COMPLETED_WITH_EXCEPTIONS')
                """, LocalDate.class);
        LocalDate start = lastClosed == null ? target : calendar.nextBusinessDay(lastClosed);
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
        if (clock.instant().isBefore(calendar.cutoff(date))) {
            throw new TooEarlyException(date);
        }
        UUID token = UUID.randomUUID();
        if (!claim(date, token)) {
            Run existing = find(date).orElseThrow();
            if (COMPLETED.equals(existing.status())) {
                return existing.asAlreadyCompleted();
            }
            throw new RunInProgressException(date);
        }
        try {
            int[] result = process(date, token);
            String status = result[1] == 0 ? COMPLETED : WITH_EXCEPTIONS;
            jdbc.update("""
                    UPDATE accounts_service.eod_runs
                    SET status = ?, completed_at = ?, accounts_processed = ?, exceptions = ?, claimed_until = NULL, error = NULL
                    WHERE business_date = ? AND claim_token = ?
                    """, status, now(), result[0], result[1], date, token);
            log.info("End-of-day close for {} finished as {} ({} accounts, {} exceptions)", date, status, result[0], result[1]);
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

    public Optional<Run> find(LocalDate date) {
        return jdbc.query("""
                SELECT business_date, status, accounts_processed, exceptions, started_at, completed_at, error
                FROM accounts_service.eod_runs WHERE business_date = ?
                """, (rs, row) -> new Run(rs.getObject("business_date", LocalDate.class), rs.getString("status"),
                rs.getInt("accounts_processed"), rs.getInt("exceptions"), rs.getObject("started_at", OffsetDateTime.class),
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

    /** Returns {accounts processed, accounts that failed}. */
    private int[] process(LocalDate date, UUID token) {
        boolean monthEnd = calendar.isMonthEnd(date);
        int days = calendar.daysCovered(date);
        int processed = 0;
        int failed = 0;
        long after = 0;
        while (true) {
            List<Long> ids = jdbc.queryForList("""
                    SELECT id FROM accounts_service.accounts
                    WHERE id > ? AND created_at < ? ORDER BY id LIMIT ?
                    """, Long.class, after, calendar.cutoffLocal(date), PAGE);
            if (ids.isEmpty()) {
                return new int[] {processed, failed};
            }
            for (long id : ids) {
                processed++;
                try {
                    tx.executeWithoutResult(status -> processAccount(id, date, days, monthEnd));
                    jdbc.update("DELETE FROM accounts_service.eod_exceptions WHERE business_date = ? AND account_id = ?", date, id);
                } catch (RuntimeException failure) {
                    failed++;
                    recordException(date, id, failure);
                }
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

    private void recordException(LocalDate date, long accountId, RuntimeException failure) {
        String message = String.valueOf(failure.getMessage());
        message = message.substring(0, Math.min(500, message.length()));
        log.error("End-of-day {} failed for account {}", date, accountId, failure);
        jdbc.update("DELETE FROM accounts_service.eod_exceptions WHERE business_date = ? AND account_id = ?", date, accountId);
        jdbc.update("""
                INSERT INTO accounts_service.eod_exceptions (business_date, account_id, error, occurred_at)
                VALUES (?, ?, ?, ?)
                """, date, accountId, message, now());
    }

    private void processAccount(long id, LocalDate date, int days, boolean monthEnd) {
        Account account = accounts.findByIdForUpdate(id).orElse(null);
        if (account == null) {
            return;
        }
        int scale = LedgerCurrency.scale(account.getCurrency());
        BigDecimal closing = journalBalance(id, date);
        if (account.isCreditCard()) {
            creditCards.close(account, closing, date, days, monthEnd);
            snapshot(account, closing, date);
            return;
        }
        boolean active = account.getStatus() == Account.Status.ACTIVE;
        BigDecimal rate = properties.interestRate(account.getAccountType());
        if (active && rate.signum() > 0 && closing.signum() > 0) {
            accrue(account, closing, date, days, rate);
        }
        if (monthEnd) {
            // Interest already accrued is paid whatever the account's status now (a frozen account can be
            // credited); a closed account cannot be, and closing is blocked while interest is postable.
            if (account.getStatus() != Account.Status.CLOSED) {
                postInterest(account, date, scale);
            }
            if (active) {
                chargeMonthlyFee(account, date, scale);
            }
        }
        snapshot(account, closing, date);
    }

    /** Sum of the account's customer journal lines in entries up to the business date, credits positive. */
    BigDecimal journalBalance(long accountId, LocalDate date) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE l.side WHEN 'C' THEN l.amount ELSE -l.amount END), 0)
                FROM accounts_service.journal_lines l JOIN accounts_service.journal_entries e ON e.id = l.entry_id
                WHERE l.customer_account_id = ? AND e.business_date <= ?
                """, BigDecimal.class, accountId, date);
    }

    private void accrue(Account account, BigDecimal principal, LocalDate date, int days, BigDecimal rate) {
        BigDecimal amount = InterestCalculator.accrue(principal, rate, days);
        jdbc.update("""
                INSERT INTO accounts_service.interest_accruals (account_id, business_date, days, principal, annual_rate, amount)
                SELECT ?, ?, ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?)
                """, account.getId(), date, days, principal, rate, amount, account.getId(), date);
    }

    /**
     * Posts unposted accruals plus the carried residue, rounded DOWN to the currency's smallest unit. The
     * remainder is carried to the next posting, so nothing is rounded away.
     */
    private void postInterest(Account account, LocalDate date, int scale) {
        BigDecimal accrued = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0) FROM accounts_service.interest_accruals
                WHERE account_id = ? AND posted_entry_id IS NULL AND business_date <= ?
                """, BigDecimal.class, account.getId(), date);
        BigDecimal carried = jdbc.query("SELECT residue FROM accounts_service.interest_carry WHERE account_id = ?",
                (rs, row) -> rs.getBigDecimal(1), account.getId()).stream().findFirst().orElse(BigDecimal.ZERO);
        BigDecimal total = accrued.add(carried);
        BigDecimal interest = InterestCalculator.toPostable(total, scale);
        if (interest.signum() <= 0) {
            return; // below one unit: accruals stay unposted and keep adding up
        }
        UUID operation = operation("interest", account.getId(), date.toString());
        // Effective from the next business day: it is not part of this date's closing balance.
        long entry = reservations.applySystemPosting(account, operation, interest, "INTEREST",
                GlAccount.INTEREST_EXPENSE, calendar.nextBusinessDay(date), "Interest to " + date);
        jdbc.update("""
                UPDATE accounts_service.interest_accruals SET posted_entry_id = ?
                WHERE account_id = ? AND posted_entry_id IS NULL AND business_date <= ?
                """, entry, account.getId(), date);
        BigDecimal residue = total.subtract(interest);
        if (jdbc.update("UPDATE accounts_service.interest_carry SET residue = ? WHERE account_id = ?", residue, account.getId()) == 0) {
            jdbc.update("INSERT INTO accounts_service.interest_carry (account_id, residue) VALUES (?, ?)", account.getId(), residue);
        }
    }

    /**
     * Charges the monthly fee once per calendar month, never taking more than the available balance. Any
     * shortfall is recorded in {@code fee_arrears} and is not collected later (waived unless an operator acts).
     */
    private void chargeMonthlyFee(Account account, LocalDate date, int scale) {
        BigDecimal fee = properties.monthlyFee(account.getAccountType()).setScale(scale, RoundingMode.HALF_EVEN);
        if (fee.signum() <= 0) {
            return;
        }
        YearMonth period = YearMonth.from(date);
        UUID operation = operation("fee", account.getId(), period.toString());
        Integer charged = jdbc.queryForObject("""
                SELECT COUNT(*) FROM accounts_service.account_postings WHERE account_id = ? AND operation_id = ?
                """, Integer.class, account.getId(), operation);
        Integer recorded = jdbc.queryForObject("""
                SELECT COUNT(*) FROM accounts_service.fee_arrears WHERE account_id = ? AND period = ?
                """, Integer.class, account.getId(), period.toString());
        if ((charged != null && charged > 0) || (recorded != null && recorded > 0)) {
            return;
        }
        BigDecimal available = account.getBalance().subtract(reservations.held(account.getId()));
        BigDecimal amount = fee.min(available).setScale(scale, RoundingMode.DOWN).max(BigDecimal.ZERO);
        if (amount.signum() > 0) {
            reservations.applySystemPosting(account, operation, amount.negate(), "MAINT_FEE", GlAccount.FEE_INCOME,
                    calendar.nextBusinessDay(date), "Monthly maintenance fee " + period);
        }
        if (amount.compareTo(fee) < 0) {
            jdbc.update("""
                    INSERT INTO accounts_service.fee_arrears (account_id, period, fee, charged, shortfall, business_date)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, account.getId(), period.toString(), fee, amount, fee.subtract(amount), date);
        }
    }

    private void snapshot(Account account, BigDecimal closing, LocalDate date) {
        jdbc.update("""
                INSERT INTO accounts_service.account_eod_snapshots
                    (account_id, business_date, account_type, status, currency, balance, held)
                SELECT ?, ?, ?, ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM accounts_service.account_eod_snapshots WHERE account_id = ? AND business_date = ?)
                """, account.getId(), date, account.getAccountType(), account.getStatus().name(), account.getCurrency(),
                closing, reservations.held(account.getId()), account.getId(), date);
    }

    private static UUID operation(String kind, long accountId, String period) {
        return UUID.nameUUIDFromBytes((kind + ":" + accountId + ":" + period).getBytes(StandardCharsets.UTF_8));
    }
}
