package com.banking.accountsservice.ledger;

import com.banking.accountsservice.dto.AccountCreateRequest;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import com.banking.accountsservice.service.MovementReservations.Action;
import com.banking.accountsservice.service.MovementReservations.Fx;
import com.banking.accountsservice.service.MovementReservations.Movement;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Cross-currency movements: posting, validation and idempotency, on the in-memory (H2) test profile. */
@SpringBootTest(properties = "ledger.test.context=cross-currency-it")
@ActiveProfiles("test")
class CrossCurrencySettlementTest {
    private static final AtomicLong USERS = new AtomicLong(930_000);

    @Autowired private AccountService accounts;
    @Autowired private MovementReservations reservations;
    @Autowired private GeneralLedger ledger;
    @Autowired private LedgerReconciliation reconciliation;
    @Autowired private JdbcTemplate jdbc;

    private final long owner = USERS.incrementAndGet();

    private long account(String balance, String currency) {
        var request = new AccountCreateRequest();
        request.setAccountType("CHECKING");
        request.setInitialBalance(new BigDecimal(balance));
        request.setCurrency(currency);
        return accounts.createAccount(request, owner).getId();
    }

    private BigDecimal balance(long id) {
        return jdbc.queryForObject("SELECT balance FROM accounts_service.accounts WHERE id = ?", BigDecimal.class, id);
    }

    private Movement movement(long from, long to, String amount) {
        return new Movement(owner, from, to, new BigDecimal(amount));
    }

    private static Fx fx(String debit, String credit, String creditCurrency, String rate, UUID quote) {
        return new Fx(debit, new BigDecimal(credit), creditCurrency, new BigDecimal(rate), quote);
    }

    private static Fx usdToEur(String credit, String rate) {
        return fx("USD", credit, "EUR", rate, UUID.randomUUID());
    }

    private String refusal(Action action, UUID op, Movement movement, Fx fx) {
        return assertThrows(ResponseStatusException.class, () -> reservations.apply(op, action, movement, fx)).getReason();
    }

    private record Leg(String gl, Long customer, String side, String currency, BigDecimal amount) {}

    private List<Leg> legs(UUID operation) {
        return jdbc.query("""
                SELECT l.gl_code, l.customer_account_id, l.side, l.currency, l.amount
                FROM accounts_service.journal_lines l JOIN accounts_service.journal_entries e ON e.id = l.entry_id
                WHERE e.operation_id = ? ORDER BY l.line_no
                """, (rs, row) -> new Leg(rs.getString(1), rs.getObject(2, Long.class), rs.getString(3),
                rs.getString(4), rs.getBigDecimal(5)), operation);
    }

    @Test
    void settlesBothLegsInTheirOwnCurrencyAndBalancesThePerCurrencyJournal() {
        long usd = account("100.00", "USD"), eur = account("5.00", "EUR");
        UUID op = UUID.randomUUID();
        Movement movement = movement(usd, eur, "50.00");
        Fx fx = usdToEur("46.00", "0.92000000");

        reservations.apply(op, Action.RESERVE, movement, fx);
        assertEquals(0, new BigDecimal("100.00").compareTo(balance(usd)), "a hold does not move money");
        reservations.apply(op, Action.COMMIT, movement, fx);

        assertEquals(0, new BigDecimal("50.00").compareTo(balance(usd)));
        assertEquals(0, new BigDecimal("51.00").compareTo(balance(eur)));
        assertEquals(List.of(
                new Leg("CUSTOMER_DEPOSITS", usd, "D", "USD", new BigDecimal("50.00")),
                new Leg("FX_POSITION_BOUGHT", null, "C", "USD", new BigDecimal("50.00")),
                new Leg("FX_POSITION_SOLD", null, "D", "EUR", new BigDecimal("46.00")),
                new Leg("CUSTOMER_DEPOSITS", eur, "C", "EUR", new BigDecimal("46.00"))), legs(op));
        var postings = jdbc.queryForList("""
                SELECT account_id, currency, amount, source FROM accounts_service.account_postings
                WHERE operation_id = ? ORDER BY account_id""", op);
        assertEquals(2, postings.size());
        assertTrue(postings.stream().allMatch(row -> "FX_MOVEMENT".equals(row.get("SOURCE"))));
        assertTrue(reconciliation.check().consistent());
    }

    @Test
    void commitAndCompensateAreIdempotent() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        UUID done = UUID.randomUUID(), released = UUID.randomUUID();
        Movement movement = movement(usd, eur, "10.00");
        Fx fx = usdToEur("9.20", "0.92");
        reservations.apply(done, Action.RESERVE, movement, fx);
        reservations.apply(done, Action.RESERVE, movement, fx);
        reservations.apply(done, Action.COMMIT, movement, fx);
        reservations.apply(done, Action.COMMIT, movement, fx);
        assertEquals(0, new BigDecimal("90.00").compareTo(balance(usd)));
        assertEquals(0, new BigDecimal("9.20").compareTo(balance(eur)));

        reservations.apply(released, Action.RESERVE, movement, fx);
        reservations.apply(released, Action.COMPENSATE, movement, fx);
        assertEquals(0, new BigDecimal("90.00").compareTo(balance(usd)));
        assertTrue(legs(released).isEmpty());
        assertTrue(reconciliation.check().consistent());
    }

    @Test
    void anOperationCannotBeReplayedWithAnotherRateAmountOrQuote() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        UUID op = UUID.randomUUID(), quote = UUID.randomUUID();
        Movement movement = movement(usd, eur, "10.00");
        reservations.apply(op, Action.RESERVE, movement, fx("USD", "9.20", "EUR", "0.92", quote));

        assertEquals("Movement does not match reservation",
                refusal(Action.COMMIT, op, movement, fx("USD", "9.21", "EUR", "0.921", quote)));
        assertEquals("Movement does not match reservation",
                refusal(Action.COMMIT, op, movement, fx("USD", "9.20", "EUR", "0.92", UUID.randomUUID())));
        assertEquals("Movement does not match reservation",
                refusal(Action.COMMIT, op, movement, null));
    }

    @Test
    void refusesCurrenciesThatDoNotMatchTheAccounts() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        Movement movement = movement(usd, eur, "10.00");
        assertEquals("CURRENCY_MISMATCH", refusal(Action.RESERVE, UUID.randomUUID(), movement,
                fx("GBP", "9.20", "EUR", "0.92", UUID.randomUUID())));
        assertEquals("CURRENCY_MISMATCH", refusal(Action.RESERVE, UUID.randomUUID(), movement,
                fx("USD", "9.20", "GBP", "0.92", UUID.randomUUID())));
        // Unquoted: the old rule stays.
        assertEquals("CURRENCY_MISMATCH", assertThrows(ResponseStatusException.class,
                () -> reservations.apply(UUID.randomUUID(), Action.RESERVE, movement)).getReason());
    }

    @Test
    void refusesAnAmountThatDoesNotFollowFromTheRate() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        Movement movement = movement(usd, eur, "50.00");
        // 50 * 0.92 = 46.00 exactly. There is no tolerance: one minor unit either way is refused.
        reservations.apply(UUID.randomUUID(), Action.RESERVE, movement, usdToEur("46.00", "0.92"));
        assertEquals("FX_RATE_MISMATCH", refusal(Action.RESERVE, UUID.randomUUID(), movement, usdToEur("46.01", "0.92")));
        assertEquals("FX_RATE_MISMATCH", refusal(Action.RESERVE, UUID.randomUUID(), movement, usdToEur("45.99", "0.92")));
        assertEquals("FX_RATE_MISMATCH", refusal(Action.RESERVE, UUID.randomUUID(), movement, usdToEur("50.00", "0.92")));
    }

    @Test
    void theCreditIsTheProductRoundedDownNotToNearest() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        // 10.00 * 0.92899 = 9.2899: to nearest that is 9.29, but the bank rounds down, so 9.28 is the credit.
        Movement movement = movement(usd, eur, "10.00");
        assertEquals("FX_RATE_MISMATCH", refusal(Action.RESERVE, UUID.randomUUID(), movement, usdToEur("9.29", "0.92899")));
        reservations.apply(UUID.randomUUID(), Action.RESERVE, movement, usdToEur("9.28", "0.92899"));
    }

    @Test
    void refusesAnAmountThatConvertsToNothing() {
        long jpy = account("1000", "JPY"), usd = account("0.00", "USD");
        // 1 JPY * 0.0066 = 0.0066 USD, which rounds down to 0.00: nothing to credit.
        Movement movement = movement(jpy, usd, "1.00");
        assertEquals("FX_AMOUNT_TOO_SMALL", refusal(Action.RESERVE, UUID.randomUUID(), movement,
                fx("JPY", "0.01", "USD", "0.00660000", UUID.randomUUID())));
        // A zero credit is not even a valid command (the Fx record rejects it as INVALID_ARGUMENT upstream).
        assertThrows(IllegalArgumentException.class, () -> fx("JPY", "0.00", "USD", "0.00660000", UUID.randomUUID()));
    }

    @Test
    void refusesAmountsThatDoNotFitTheCurrencyScale() {
        long usd = account("100.00", "USD"), jpy = account("0", "JPY");
        // JPY has no minor unit: 7500.50 cannot be credited.
        assertEquals("FX_SCALE", refusal(Action.RESERVE, UUID.randomUUID(), movement(usd, jpy, "50.00"),
                fx("USD", "7500.50", "JPY", "150.01", UUID.randomUUID())));
        // And a JPY source debit has no decimals either.
        long jpySource = account("10000", "JPY"), eur = account("0.00", "EUR");
        assertEquals("FX_SCALE", refusal(Action.RESERVE, UUID.randomUUID(), movement(jpySource, eur, "1000.50"),
                fx("JPY", "6.00", "EUR", "0.006", UUID.randomUUID())));
        // A whole-yen credit settles.
        UUID op = UUID.randomUUID();
        Movement ok = movement(usd, jpy, "50.00");
        Fx fx = fx("USD", "7500", "JPY", "150.00000000", UUID.randomUUID());
        reservations.apply(op, Action.RESERVE, ok, fx);
        reservations.apply(op, Action.COMMIT, ok, fx);
        assertEquals(0, new BigDecimal("7500").compareTo(balance(jpy)));
    }

    @Test
    void aHeldDebitLeavesLessToSpendAndAPendingCreditCountsInTheDestinationCurrency() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        Fx first = usdToEur("69.00", "0.92");
        Movement big = movement(usd, eur, "75.00");
        reservations.apply(UUID.randomUUID(), Action.RESERVE, big, first);
        assertEquals(0, new BigDecimal("75.00").compareTo(reservations.held(usd)));
        var failure = assertThrows(ResponseStatusException.class, () -> reservations.apply(UUID.randomUUID(),
                Action.RESERVE, movement(usd, eur, "30.00"), usdToEur("27.60", "0.92")));
        assertEquals("INSUFFICIENT_FUNDS", failure.getReason());
        // The destination is credited in euros, not the 75 dollars that were held.
        assertEquals(0, new BigDecimal("69.00").compareTo(jdbc.queryForObject("""
                SELECT COALESCE(SUM(COALESCE(credit_amount, amount)), 0) FROM accounts_service.movement_reservations
                WHERE state = 'RESERVED' AND to_account_id = ?""", BigDecimal.class, eur)));
    }

    @Test
    void aCrossCurrencyEntryCanBeReversedAndStaysBalancedPerCurrency() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        UUID op = UUID.randomUUID();
        Movement movement = movement(usd, eur, "50.00");
        Fx fx = usdToEur("46.00", "0.92");
        reservations.apply(op, Action.RESERVE, movement, fx);
        reservations.apply(op, Action.COMMIT, movement, fx);
        long entry = jdbc.queryForObject("SELECT id FROM accounts_service.journal_entries WHERE operation_id = ?",
                Long.class, op);

        ledger.reverse(entry, "customer dispute");

        assertEquals(0, new BigDecimal("100.00").compareTo(balance(usd)));
        assertEquals(0, new BigDecimal("0.00").compareTo(balance(eur)));
        assertTrue(reconciliation.check().consistent());
    }

    @Test
    void theFxMovementNeedsBothAccounts() {
        long usd = account("100.00", "USD");
        assertThrows(IllegalArgumentException.class, () -> reservations.apply(UUID.randomUUID(), Action.RESERVE,
                new Movement(owner, usd, null, new BigDecimal("10.00")), usdToEur("9.20", "0.92")));
    }

    @Test
    void fxValueObjectRejectsNonsense() {
        UUID quote = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> fx("USD", "9.20", "USD", "0.92", quote));
        assertThrows(IllegalArgumentException.class, () -> fx("USD", "0", "EUR", "0.92", quote));
        assertThrows(IllegalArgumentException.class, () -> fx("USD", "9.20", "EUR", "0", quote));
        assertThrows(ArithmeticException.class, () -> fx("USD", "9.205", "EUR", "0.92", quote));
        assertThrows(ArithmeticException.class, () -> fx("USD", "9.20", "EUR", "0.123456789", quote));
    }
}
