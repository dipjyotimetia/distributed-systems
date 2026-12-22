package com.banking.accountsservice.creditcard;

import com.banking.accountsservice.dto.AccountCreateRequest;
import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.ledger.EodService;
import com.banking.accountsservice.ledger.LedgerReconciliation;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import com.banking.accountsservice.service.MovementReservations.Action;
import com.banking.accountsservice.service.MovementReservations.Movement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A card from application to its second statement. In 2026 the last business days are 30 January and
 * 27 February, so the January statement is due on 24 February (25 days later).
 */
@SpringBootTest(properties = "ledger.test.context=credit-card")
@ActiveProfiles("test")
@Import(CreditCardTest.MovableClock.class)
class CreditCardTest {
    private static final AtomicLong USERS = new AtomicLong(970_000);
    private static final LocalDate JANUARY = LocalDate.of(2026, 1, 30);
    private static final LocalDate DUE = LocalDate.of(2026, 2, 24);
    private static final LocalDate FEBRUARY = LocalDate.of(2026, 2, 27);
    static final AtomicReference<Instant> NOW = new AtomicReference<>();

    @TestConfiguration
    static class MovableClock {
        @Bean
        @Primary
        Clock testClock() {
            return new Clock() {
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) { return this; }
                @Override public Instant instant() { return NOW.get(); }
            };
        }
    }

    @Autowired private CreditCardService cards;
    @Autowired private AccountService accounts;
    @Autowired private MovementReservations movements;
    @Autowired private EodService eod;
    @Autowired private LedgerReconciliation reconciliation;
    @Autowired private JdbcTemplate jdbc;

    private long owner;
    private long card;
    private long everyday;

    @BeforeEach
    void openCard() {
        owner = USERS.incrementAndGet();
        on(LocalDate.of(2026, 1, 5));
        for (String table : new String[] {"eod_exceptions", "account_eod_snapshots", "eod_runs"}) {
            jdbc.update("DELETE FROM accounts_service." + table);
        }
        card = cards.apply(owner, amount("2000"), amount("6000"), amount("3000")).account().getId();
        var request = new AccountCreateRequest();
        request.setAccountType("CHECKING");
        request.setInitialBalance(amount("5000"));
        everyday = accounts.createAccount(request, owner).getId();
        jdbc.update("UPDATE accounts_service.accounts SET created_at = TIMESTAMP '2026-01-01 00:00:00'");
    }

    private static void on(LocalDate date) {
        NOW.set(date.atTime(10, 0).toInstant(ZoneOffset.UTC));
    }

    private void close(LocalDate date) {
        NOW.set(date.atTime(23, 30).toInstant(ZoneOffset.UTC));
        assertEquals("COMPLETED", eod.closeBusinessDate(date).status());
    }

    private void move(Long from, Long to, String amount) {
        UUID operation = UUID.randomUUID();
        var movement = new Movement(owner, from, to, amount(amount));
        movements.apply(operation, Action.RESERVE, movement);
        movements.apply(operation, Action.COMMIT, movement);
    }

    private static BigDecimal amount(String value) {
        return new BigDecimal(value);
    }

    private static void same(String expected, BigDecimal actual) {
        assertEquals(0, amount(expected).compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }

    private static void refused(String reason, org.junit.jupiter.api.function.Executable call) {
        assertEquals(reason, assertThrows(ResponseStatusException.class, call).getReason());
    }

    private String outcome(LocalDate statement) {
        return jdbc.queryForObject("""
                SELECT outcome FROM accounts_service.credit_card_statements WHERE account_id = ? AND statement_date = ?
                """, String.class, card, statement);
    }

    @Test
    void spendingUsesTheLimitAndRepayingRestoresIt() {
        move(card, null, "1500.00");
        var view = cards.find(card, owner);
        same("1500", view.owing());
        assertEquals("MOVEMENT", view.activity().getFirst().source());
        same("-1500", view.activity().getFirst().amount());
        same("500", view.available());
        same("-1500", accounts.getAccountById(card, owner).getBalance());
        same("500", accounts.getAccountById(card, owner).getAvailableBalance());

        refused("INSUFFICIENT_FUNDS", () -> move(card, null, "500.01"));
        move(everyday, card, "1500.00");
        same("2000", cards.find(card, owner).available());

        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM accounts_service.journal_lines
                WHERE customer_account_id = ? AND gl_code <> 'CARD_RECEIVABLES'
                """, Integer.class, card));
        assertTrue(reconciliation.check().consistent());
    }

    @Test
    void aPendingPurchaseHoldsPartOfTheLimit() {
        movements.apply(UUID.randomUUID(), Action.RESERVE, new Movement(owner, card, null, amount("1200")));
        same("800", cards.find(card, owner).available());
        refused("INSUFFICIENT_FUNDS", () -> move(card, null, "900"));
    }

    @Test
    void moneyCannotBeMovedOutOfACard() {
        refused("CREDIT_CARD_PURCHASES_ONLY", () -> move(card, everyday, "10"));
        refused("CREDIT_CARD_PURCHASES_ONLY", () -> movements.applyOutbound(UUID.randomUUID(), Action.RESERVE,
                new Movement(owner, card, null, amount("10"))));
        refused("CREDIT_CARD_PURCHASES_ONLY", () -> movements.applyExact(UUID.randomUUID(), Action.RESERVE,
                new Movement(owner, card, null, amount("10")), "AUD", false));
    }

    @Test
    void payingTheStatementInFullCostsNothing() {
        move(card, null, "1000.00");
        close(JANUARY);
        var statement = cards.find(card, owner).statement();
        same("1000", statement.closingBalance());
        same("25", statement.minimumDue());
        assertEquals(DUE, statement.dueDate());

        on(LocalDate.of(2026, 2, 10));
        move(everyday, card, "400.00");
        same("600", cards.find(card, owner).statement().remaining());
        same("0", cards.find(card, owner).statement().minimumRemaining());
        move(everyday, card, "600.00");
        move(card, null, "300.00");
        close(DUE);
        close(FEBRUARY);

        assertEquals("PAID", outcome(JANUARY));
        same("300", cards.find(card, owner).owing());
        assertFalse(cards.find(card, owner).chargingInterest());
    }

    @Test
    void payingLessThanTheStatementStartsInterest() {
        move(card, null, "1025.00");
        close(JANUARY);
        on(LocalDate.of(2026, 2, 10));
        move(everyday, card, "25.00");
        close(DUE);
        assertEquals("MINIMUM", outcome(JANUARY));
        assertTrue(cards.find(card, owner).chargingInterest());
        close(FEBRUARY);
        eod.closeBusinessDate(FEBRUARY);

        // 1000 at 19.99% for four days: the due date, then a Friday that also covers its weekend.
        same("2.19", cards.find(card, owner).owing().subtract(amount("1000")));
        same("1000", cards.find(card, owner).statement().closingBalance());
        assertTrue(reconciliation.check().consistent());
        assertTrue(reconciliation.check(false).consistent());
    }

    @Test
    void missingTheMinimumAddsALateFeeEvenPastTheLimit() {
        move(card, null, "2000.00");
        close(JANUARY);
        close(DUE);
        assertEquals("MISSED", outcome(JANUARY));
        same("2020", cards.find(card, owner).owing());
        same("-20", cards.find(card, owner).available());
        refused("INSUFFICIENT_FUNDS", () -> move(card, null, "0.01"));
        move(everyday, card, "2020.00");
        same("0", cards.find(card, owner).owing());
    }

    @Test
    void anApplicationIsDecidedOnWhatTheCustomerCanRepay() {
        long applicant = USERS.incrementAndGet();
        var declined = cards.apply(applicant, amount("5000"), amount("3100"), amount("3000"));
        assertFalse(declined.approved());
        assertNull(declined.account());
        same("2600", declined.maximumLimit());
        assertTrue(cards.apply(applicant, amount("2600"), amount("3100"), amount("3000")).approved());
        refused("CREDIT_CARD_EXISTS", () -> cards.apply(applicant, amount("1000"), amount("9000"), amount("0")));
        for (String limit : new String[] {"900", "20100", "1050"}) {
            refused("INVALID_APPLICATION", () -> cards.apply(USERS.incrementAndGet(), amount(limit), amount("9000"), amount("0")));
        }
    }

    @Test
    void aCardStaysACardAndOnlyClosesWhenRepaid() {
        assertThrows(ResponseStatusException.class, () -> accounts.updateAccount(card, owner, "CHECKING", null));
        move(card, null, "10.00");
        assertThrows(ResponseStatusException.class, () -> accounts.updateAccount(card, owner, null, Account.Status.CLOSED));
        move(everyday, card, "10.00");
        accounts.updateAccount(card, owner, null, Account.Status.CLOSED);
        assertThrows(ResponseStatusException.class, () -> cards.find(everyday, owner));
        assertThrows(ResponseStatusException.class, () -> cards.find(card, owner + 1));
    }
}
