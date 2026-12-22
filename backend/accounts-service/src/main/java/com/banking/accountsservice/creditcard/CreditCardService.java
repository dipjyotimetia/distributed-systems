package com.banking.accountsservice.creditcard;

import com.banking.accountsservice.dto.AccountResponse;
import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.repository.AccountRepository;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

@Service
public class CreditCardService {
    /** @param maximumLimit the most the customer could have asked for; below the smallest limit, no card is offered */
    public record Decision(boolean approved, BigDecimal maximumLimit, AccountResponse account) {}

    /**
     * @param paid money received since the statement, up to now; {@code remaining} and {@code minimumRemaining}
     *             are what is still to pay for each choice
     */
    public record Statement(LocalDate statementDate, LocalDate dueDate, BigDecimal closingBalance, BigDecimal minimumDue,
                            BigDecimal paid, BigDecimal remaining, BigDecimal minimumRemaining, String outcome) {}

    public record Card(long accountId, BigDecimal annualRate, BigDecimal creditLimit, BigDecimal owing,
                       BigDecimal available, BigDecimal lateFee, boolean chargingInterest,
                       BigDecimal interestToDate, Statement statement, List<Activity> activity) {}

    /** One posting. {@code description} is the statement text, for a purchase the merchant. */
    public record Activity(long id, OffsetDateTime postedAt, BigDecimal amount, String source, String description) {}

    private final AccountRepository accounts;
    private final AccountService service;
    private final MovementReservations movements;
    private final JdbcTemplate jdbc;
    private final CreditCardProperties terms;

    public CreditCardService(AccountRepository accounts, AccountService service, MovementReservations movements,
                             JdbcTemplate jdbc, CreditCardProperties terms) {
        this.accounts = accounts;
        this.service = service;
        this.movements = movements;
        this.jdbc = jdbc;
        this.terms = terms;
    }

    /** Decides on the spot and opens the card when approved. Income and expenses are used once and not stored. */
    @Transactional
    public Decision apply(long userId, BigDecimal requestedLimit, BigDecimal monthlyIncome, BigDecimal monthlyExpenses) {
        if (requestedLimit == null || monthlyIncome == null || monthlyExpenses == null
                || monthlyIncome.signum() < 0 || monthlyExpenses.signum() < 0
                || requestedLimit.compareTo(terms.minLimit()) < 0 || requestedLimit.compareTo(terms.maxLimit()) > 0
                || requestedLimit.remainder(new BigDecimal("100")).signum() != 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_APPLICATION");
        }
        if (accounts.findByUserId(userId).stream()
                .anyMatch(account -> account.isCreditCard() && account.getStatus() != Account.Status.CLOSED)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CREDIT_CARD_EXISTS");
        }
        BigDecimal affordable = CreditAssessment.affordableLimit(monthlyIncome, monthlyExpenses, terms);
        if (requestedLimit.compareTo(affordable) > 0) {
            return new Decision(false, affordable, null);
        }
        AccountResponse account;
        try {
            account = service.openCreditCard(userId, requestedLimit.setScale(2, RoundingMode.UNNECESSARY));
        } catch (DataIntegrityViolationException raced) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CREDIT_CARD_EXISTS");
        }
        jdbc.update("INSERT INTO accounts_service.credit_card_terms (account_id, annual_rate) VALUES (?, ?)",
                account.getId(), terms.annualRate());
        return new Decision(true, affordable, account);
    }

    @Transactional(readOnly = true)
    public Card find(long accountId, long userId) {
        Account account = accounts.findByIdAndUserId(accountId, userId).filter(Account::isCreditCard)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Credit card not found"));
        Statement statement = jdbc.query("""
                SELECT s.*, (SELECT COALESCE(SUM(l.amount), 0)
                             FROM accounts_service.journal_lines l
                             JOIN accounts_service.journal_entries e ON e.id = l.entry_id
                             WHERE l.customer_account_id = s.account_id AND l.side = 'C'
                               AND e.business_date > s.statement_date) AS paid
                FROM accounts_service.credit_card_statements s
                WHERE s.account_id = ? ORDER BY s.statement_date DESC LIMIT 1
                """, (rs, row) -> {
            BigDecimal closing = rs.getBigDecimal("closing_balance");
            BigDecimal minimum = rs.getBigDecimal("minimum_due");
            BigDecimal paid = rs.getBigDecimal("paid").setScale(2, RoundingMode.UNNECESSARY);
            return new Statement(rs.getObject("statement_date", LocalDate.class), rs.getObject("due_date", LocalDate.class),
                    closing, minimum, paid, rest(closing, paid), rest(minimum, paid), rs.getString("outcome"));
        }, accountId).stream().findFirst().orElse(null);
        BigDecimal accrued = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0) FROM accounts_service.interest_accruals
                WHERE account_id = ? AND posted_entry_id IS NULL
                """, BigDecimal.class, accountId);
        List<Activity> activity = jdbc.query("""
                SELECT id, posted_at, amount, source, description FROM accounts_service.account_postings
                WHERE account_id = ? ORDER BY id DESC LIMIT 50
                """, (rs, row) -> new Activity(rs.getLong("id"), rs.getObject("posted_at", OffsetDateTime.class),
                rs.getBigDecimal("amount"), rs.getString("source"), rs.getString("description")), accountId);
        return jdbc.queryForObject("SELECT annual_rate, revolving FROM accounts_service.credit_card_terms WHERE account_id = ?",
                (rs, row) -> new Card(accountId, rs.getBigDecimal("annual_rate"), account.getCreditLimit(),
                        account.getBalance().negate().max(BigDecimal.ZERO), movements.available(account), terms.lateFee(),
                        rs.getBoolean("revolving"), accrued.setScale(2, RoundingMode.DOWN), statement, activity), accountId);
    }

    private static BigDecimal rest(BigDecimal due, BigDecimal paid) {
        return due.subtract(paid).max(BigDecimal.ZERO);
    }
}
