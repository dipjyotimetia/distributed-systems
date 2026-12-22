package com.banking.accountsservice.creditcard;

import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.ledger.BusinessCalendar;
import com.banking.accountsservice.ledger.GlAccount;
import com.banking.accountsservice.ledger.InterestCalculator;
import com.banking.accountsservice.service.MovementReservations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The credit card part of the end-of-day close. For each card, in the transaction that holds its row lock:
 * the last statement is judged once its due date is closed, interest accrues while the customer is not paying in
 * full, and at month end the interest is charged and a new statement is cut. Like every other step of the close,
 * each one has a natural key, so running a date again changes nothing.
 */
@Component
public class CreditCardCycle {
    private record Due(LocalDate statementDate, BigDecimal closing, BigDecimal minimum) {}

    private final JdbcTemplate jdbc;
    private final MovementReservations postings;
    private final BusinessCalendar calendar;
    private final CreditCardProperties terms;

    public CreditCardCycle(JdbcTemplate jdbc, MovementReservations postings, BusinessCalendar calendar,
                           CreditCardProperties terms) {
        this.jdbc = jdbc;
        this.postings = postings;
        this.calendar = calendar;
        this.terms = terms;
    }

    /** @param closing the card's balance at the date's cutoff; negative while money is owed */
    @Transactional(propagation = Propagation.MANDATORY)
    public void close(Account card, BigDecimal closing, LocalDate date, int days, boolean monthEnd) {
        if (card.getStatus() == Account.Status.CLOSED) {
            return;
        }
        judgeDueStatements(card, date);
        BigDecimal owed = closing.negate().max(BigDecimal.ZERO);
        accrue(card, owed, date, days);
        if (monthEnd) {
            chargeInterest(card, date);
            cutStatement(card, owed, date);
        }
    }

    private void judgeDueStatements(Account card, LocalDate date) {
        List<Due> statements = jdbc.query("""
                SELECT statement_date, closing_balance, minimum_due FROM accounts_service.credit_card_statements
                WHERE account_id = ? AND outcome IS NULL AND due_date <= ? ORDER BY statement_date
                """, (rs, row) -> new Due(rs.getObject("statement_date", LocalDate.class),
                rs.getBigDecimal("closing_balance"), rs.getBigDecimal("minimum_due")), card.getId(), date);
        for (Due statement : statements) {
            BigDecimal paid = credits(card.getId(), statement.statementDate(), date);
            boolean inFull = paid.compareTo(statement.closing()) >= 0;
            boolean missed = paid.compareTo(statement.minimum()) < 0;
            jdbc.update("""
                    UPDATE accounts_service.credit_card_statements SET outcome = ? WHERE account_id = ? AND statement_date = ?
                    """, inFull ? "PAID" : missed ? "MISSED" : "MINIMUM", card.getId(), statement.statementDate());
            setRevolving(card.getId(), !inFull);
            if (missed && terms.lateFee().signum() > 0) {
                postings.applySystemPosting(card, operation("late-fee", card.getId(), statement.statementDate()),
                        terms.lateFee().negate(), "CARD_LATE_FEE", GlAccount.FEE_INCOME,
                        calendar.nextBusinessDay(date), "Late payment fee");
            }
        }
    }

    /** Money paid to the card, refunds included, on business dates after {@code after} up to {@code upTo}. */
    private BigDecimal credits(long accountId, LocalDate after, LocalDate upTo) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(l.amount), 0)
                FROM accounts_service.journal_lines l JOIN accounts_service.journal_entries e ON e.id = l.entry_id
                WHERE l.customer_account_id = ? AND l.side = 'C' AND e.business_date > ? AND e.business_date <= ?
                """, BigDecimal.class, accountId, after, upTo);
    }

    private void accrue(Account card, BigDecimal owed, LocalDate date, int days) {
        if (owed.signum() == 0) {
            return;
        }
        jdbc.query("SELECT annual_rate FROM accounts_service.credit_card_terms WHERE account_id = ? AND revolving",
                (rs, row) -> rs.getBigDecimal(1), card.getId()).stream().findFirst().ifPresent(rate -> jdbc.update("""
                INSERT INTO accounts_service.interest_accruals (account_id, business_date, days, principal, annual_rate, amount)
                SELECT ?, ?, ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM accounts_service.interest_accruals WHERE account_id = ? AND business_date = ?)
                """, card.getId(), date, days, owed, rate, InterestCalculator.accrue(owed, rate, days), card.getId(), date));
    }

    /** Whole cents only; the fraction of a cent left over is dropped, in the customer's favour. */
    private void chargeInterest(Account card, LocalDate date) {
        BigDecimal accrued = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0) FROM accounts_service.interest_accruals
                WHERE account_id = ? AND posted_entry_id IS NULL AND business_date <= ?
                """, BigDecimal.class, card.getId(), date);
        BigDecimal interest = InterestCalculator.toPostable(accrued, 2);
        if (interest.signum() == 0) {
            return;
        }
        long entry = postings.applySystemPosting(card, operation("card-interest", card.getId(), date), interest.negate(),
                "CARD_INTEREST", GlAccount.INTEREST_INCOME, calendar.nextBusinessDay(date), "Interest charged to " + date);
        jdbc.update("""
                UPDATE accounts_service.interest_accruals SET posted_entry_id = ?
                WHERE account_id = ? AND posted_entry_id IS NULL AND business_date <= ?
                """, entry, card.getId(), date);
    }

    private void cutStatement(Account card, BigDecimal owed, LocalDate date) {
        BigDecimal minimum = owed.multiply(terms.minimumPercent()).setScale(2, RoundingMode.UP)
                .max(terms.minimumPayment()).min(owed);
        int cut = jdbc.update("""
                INSERT INTO accounts_service.credit_card_statements
                    (account_id, statement_date, closing_balance, minimum_due, due_date, outcome)
                SELECT ?, ?, ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM accounts_service.credit_card_statements WHERE account_id = ? AND statement_date = ?)
                """, card.getId(), date, owed, minimum, date.plusDays(terms.daysToPay()),
                owed.signum() == 0 ? "NOTHING_DUE" : null, card.getId(), date);
        if (cut == 1 && owed.signum() == 0) {
            setRevolving(card.getId(), false);
        }
    }

    private void setRevolving(long accountId, boolean revolving) {
        jdbc.update("UPDATE accounts_service.credit_card_terms SET revolving = ? WHERE account_id = ?", revolving, accountId);
    }

    private static UUID operation(String kind, long accountId, LocalDate date) {
        return UUID.nameUUIDFromBytes((kind + ":" + accountId + ":" + date).getBytes(StandardCharsets.UTF_8));
    }
}
