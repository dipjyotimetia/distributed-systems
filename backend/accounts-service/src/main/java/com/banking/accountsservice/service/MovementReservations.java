package com.banking.accountsservice.service;

import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.ledger.GeneralLedger;
import com.banking.accountsservice.ledger.GlAccount;
import com.banking.accountsservice.ledger.LedgerCurrency;
import com.banking.accountsservice.repository.AccountRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

@Service
public class MovementReservations {
    /** {@code toUserId} is the owner of the destination when that is another customer, otherwise null. */
    public record Movement(long userId, Long fromAccountId, Long toAccountId, BigDecimal amount, Long toUserId) {
        public Movement(long userId, Long fromAccountId, Long toAccountId, BigDecimal amount) {
            this(userId, fromAccountId, toAccountId, amount, null);
        }

        public Movement {
            if (userId <= 0 || Objects.equals(fromAccountId, toAccountId) || amount == null) {
                throw new IllegalArgumentException("Invalid movement");
            }
            amount = amount.setScale(2, RoundingMode.UNNECESSARY);
            if (amount.signum() <= 0 || amount.precision() > 19) {
                throw new IllegalArgumentException("Invalid movement amount");
            }
            if (toUserId != null && (toUserId <= 0 || toUserId == userId || fromAccountId == null || toAccountId == null)) {
                throw new IllegalArgumentException("Invalid destination owner");
            }
        }

        long ownerOf(Long accountId) {
            return toUserId != null && accountId.equals(toAccountId) ? toUserId : userId;
        }
    }

    /** What each account's statement says about the movement. Kept from RESERVE; either side may be null. */
    public record Narrative(String from, String to) {
        public static final Narrative NONE = new Narrative(null, null);
        private static final int MAX = 140;

        public Narrative {
            for (String text : new String[] {from, to}) {
                if (text != null && (text.isBlank() || text.length() > MAX || text.chars().anyMatch(Character::isISOControl))) {
                    throw new IllegalArgumentException("Invalid narrative");
                }
            }
        }
    }

    /**
     * The credit leg of a cross-currency movement. {@link Movement#amount()} is the debit leg, in
     * {@code debitCurrency}; the destination receives {@code creditAmount} in {@code creditCurrency}. The rate
     * is the customer rate (credit per one unit of debit) the credit amount was derived from, and the quote is
     * the transactions-service rate lock it came from. Amounts and rate are normalised to scales 2 and 8.
     */
    public record Fx(String debitCurrency, BigDecimal creditAmount, String creditCurrency, BigDecimal rate,
                     UUID quoteId) {
        public Fx {
            if (debitCurrency == null || !debitCurrency.matches("[A-Z]{3}")
                    || creditCurrency == null || !creditCurrency.matches("[A-Z]{3}")
                    || debitCurrency.equals(creditCurrency) || creditAmount == null || rate == null
                    || quoteId == null) {
                throw new IllegalArgumentException("Invalid cross-currency movement");
            }
            creditAmount = creditAmount.setScale(2, RoundingMode.UNNECESSARY);
            rate = rate.setScale(8, RoundingMode.UNNECESSARY);
            if (creditAmount.signum() <= 0 || creditAmount.precision() > 19 || rate.signum() <= 0
                    || rate.precision() > 19) {
                throw new IllegalArgumentException("Invalid cross-currency amount or rate");
            }
        }
    }

    public enum Action { RESERVE, COMMIT, COMPENSATE }

    private record Reservation(Movement movement, String state, String currency, String scope, Fx fx,
                               Narrative narrative) {}

    /** Source of the account postings and the journal entry of a cross-currency movement. */
    static final String FX_SOURCE = "FX_MOVEMENT";

    private final AccountRepository accounts;
    private final JdbcTemplate jdbc;
    private final GeneralLedger ledger;

    public MovementReservations(AccountRepository accounts, JdbcTemplate jdbc, GeneralLedger ledger) {
        this.accounts = accounts;
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    @Transactional
    public void apply(UUID operation, Action action, Movement movement) {
        apply(operation, action, movement, Narrative.NONE);
    }

    @Transactional
    public void apply(UUID operation, Action action, Movement movement, Narrative narrative) {
        apply(operation, action, movement, null, null, null, null, narrative);
    }

    /**
     * Account to account movement across two currencies. {@code fx} is validated on RESERVE against the
     * accounts' currencies, the currencies' minor units and the rate, and replayed identically afterwards.
     */
    @Transactional
    public void apply(UUID operation, Action action, Movement movement, Fx fx) {
        apply(operation, action, movement, fx, Narrative.NONE);
    }

    @Transactional
    public void apply(UUID operation, Action action, Movement movement, Fx fx, Narrative narrative) {
        apply(operation, action, movement, null, null, null, fx, narrative);
    }

    @Transactional
    public void applyOutbound(UUID operation, Action action, Movement movement) {
        if (movement.fromAccountId() == null || movement.toAccountId() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Outbound payments require one source account");
        }
        apply(operation, action, movement, "AUD", null, null, null, Narrative.NONE);
    }

    @Transactional
    public void applyExact(UUID operation, Action action, Movement movement, String currency, boolean outbound) {
        if (!currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Invalid currency");
        }
        int scale = java.util.Currency.getInstance(currency).getDefaultFractionDigits();
        if (scale < 0 || scale > 2) throw new IllegalArgumentException("Unsupported currency scale");
        BigDecimal amount = movement.amount().setScale(scale, RoundingMode.UNNECESSARY);
        movement = new Movement(movement.userId(), movement.fromAccountId(), movement.toAccountId(), amount);
        apply(operation, action, movement, currency, currency, outbound ? "OUTBOUND" : "INTERNAL", null,
                Narrative.NONE);
    }

    private void apply(UUID operation, Action action, Movement movement, String currency, String binding, String scope,
                       Fx fx, Narrative narrative) {
        if (fx != null && movement.toUserId() != null) {
            throw new IllegalArgumentException("A payment to another customer is single currency");
        }
        if (fx != null && (movement.fromAccountId() == null || movement.toAccountId() == null)) {
            throw new IllegalArgumentException("A cross-currency movement needs a source and a destination account");
        }
        var locked = Stream.of(movement.fromAccountId(), movement.toAccountId())
                .filter(Objects::nonNull).sorted()
                .map(id -> accounts.findOwnedForUpdate(id, movement.ownerOf(id)))
                .flatMap(java.util.Optional::stream)
                .toList();
        int expected = (movement.fromAccountId() == null ? 0 : 1) + (movement.toAccountId() == null ? 0 : 1);
        if (action != Action.COMPENSATE && locked.size() != expected) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found");
        }
        Account from = locked.stream().filter(account -> account.getId().equals(movement.fromAccountId())).findFirst().orElse(null);
        Account to = locked.stream().filter(account -> account.getId().equals(movement.toAccountId())).findFirst().orElse(null);
        if (action == Action.RESERVE && fx != null) {
            if (from == null || to == null
                    || !from.getCurrency().equals(fx.debitCurrency()) || !to.getCurrency().equals(fx.creditCurrency())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "CURRENCY_MISMATCH");
            }
            validateFx(movement, fx);
        } else if (action == Action.RESERVE && ((currency != null
                && locked.stream().anyMatch(account -> !currency.equals(account.getCurrency())))
                || (from != null && to != null && !from.getCurrency().equals(to.getCurrency())))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "CURRENCY_MISMATCH");
        }
        var rows = jdbc.query("""
                SELECT * FROM accounts_service.movement_reservations WHERE operation_id = ?
                """, (rs, row) -> new Reservation(new Movement(rs.getLong("user_id"),
                rs.getObject("from_account_id", Long.class), rs.getObject("to_account_id", Long.class),
                rs.getBigDecimal("amount"), rs.getObject("to_user_id", Long.class)), rs.getString("state"),
                rs.getString("requested_currency"), rs.getString("requested_scope"), readFx(rs),
                new Narrative(rs.getString("from_narrative"), rs.getString("to_narrative"))), operation);
        if (!rows.isEmpty()) {
            var reservation = rows.get(0);
            if (!reservation.movement().equals(movement) || !Objects.equals(binding, reservation.currency())
                    || !Objects.equals(scope, reservation.scope()) || !Objects.equals(fx, reservation.fx())) {
                throw conflict("Movement does not match reservation");
            }
            if (action == Action.RESERVE && !"COMPENSATED".equals(reservation.state())) {
                return;
            }
            String outcome = action == Action.COMMIT ? "COMMITTED" : "COMPENSATED";
            if (action != Action.RESERVE && outcome.equals(reservation.state())) {
                return;
            }
            if (action == Action.RESERVE || !"RESERVED".equals(reservation.state())) {
                throw conflict("Movement already resolved");
            }
            if (action == Action.COMMIT) {
                boolean outbound = "OUTBOUND".equals(scope) || (currency != null && binding == null);
                String source = fx != null ? FX_SOURCE : outbound ? "OUTBOUND_PAYMENT" : "MOVEMENT";
                if (from != null) applyPosting(from, operation, movement.amount().negate(), source,
                        reservation.narrative().from());
                if (to != null) applyPosting(to, operation, fx != null ? fx.creditAmount() : movement.amount(), source,
                        reservation.narrative().to());
                // One balanced journal for the whole movement, in the same transaction as the postings.
                if (fx != null) {
                    ledger.postFxMovement(operation, source, from.getId(), to.getId(), fx.debitCurrency(),
                            movement.amount(), fx.creditCurrency(), fx.creditAmount());
                } else {
                    String journalCurrency = from != null ? from.getCurrency() : to.getCurrency();
                    ledger.postMovement(operation, source, movement.fromAccountId(), movement.toAccountId(),
                            journalCurrency, movement.amount());
                }
                accounts.flush();
            }
            jdbc.update("UPDATE accounts_service.movement_reservations SET state = ? WHERE operation_id = ?", outcome, operation);
            return;
        }

        if (action == Action.COMMIT) {
            throw conflict("Movement reservation missing");
        }
        if (action == Action.RESERVE) {
            for (Account account : locked) {
                if (account.getStatus() != Account.Status.ACTIVE) {
                    throw conflict("Account is not active");
                }
            }
            // A credit card pays for purchases, which cards-service sends as plain one-sided debits. A transfer, an
            // outbound payment or a withdrawal (always sent with a currency) would be a cash advance.
            if (from != null && from.isCreditCard() && (to != null || currency != null)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "CREDIT_CARD_PURCHASES_ONLY");
            }
            if (from != null && available(from).compareTo(movement.amount()) < 0) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "INSUFFICIENT_FUNDS");
            }
            BigDecimal credit = fx != null ? fx.creditAmount() : movement.amount();
            if (to != null && to.getBalance().add(pendingCredits(to.getId())).add(credit).precision() > 19) {
                throw conflict("Destination balance exceeds the supported range");
            }
        }
        // A compensation without a reservation prevents a delayed reserve request from acquiring a hold.
        jdbc.update("""
                INSERT INTO accounts_service.movement_reservations
                    (operation_id, user_id, from_account_id, to_account_id, amount, original_from, original_to, state,
                     requested_currency, requested_scope,
                     debit_currency, credit_amount, credit_currency, fx_rate, fx_quote_id,
                     to_user_id, from_narrative, to_narrative)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, operation, movement.userId(), movement.fromAccountId(), movement.toAccountId(), movement.amount(),
                from == null ? null : from.getBalance(), to == null ? null : to.getBalance(),
                action == Action.RESERVE ? "RESERVED" : "COMPENSATED", binding, scope,
                fx == null ? null : fx.debitCurrency(), fx == null ? null : fx.creditAmount(),
                fx == null ? null : fx.creditCurrency(), fx == null ? null : fx.rate(),
                fx == null ? null : fx.quoteId(), movement.toUserId(), narrative.from(), narrative.to());
    }

    private static Fx readFx(java.sql.ResultSet rs) throws java.sql.SQLException {
        String debitCurrency = rs.getString("debit_currency");
        if (debitCurrency == null) {
            return null;
        }
        return new Fx(debitCurrency, rs.getBigDecimal("credit_amount"), rs.getString("credit_currency"),
                rs.getBigDecimal("fx_rate"), rs.getObject("fx_quote_id", UUID.class));
    }

    /**
     * Each amount must fit its currency's minor unit (and the two decimals the ledger stores), and the credit
     * must be the debit times the rate to within one minor unit of the credit currency. The customer rate has at
     * most 8 decimals and the caller rounds the product half-even to the minor unit, so a correct caller is
     * within half a unit; one unit leaves room for another rounding mode without accepting a different rate.
     */
    static void validateFx(Movement movement, Fx fx) {
        int debitScale = minorUnits(fx.debitCurrency());
        int creditScale = minorUnits(fx.creditCurrency());
        if (movement.amount().stripTrailingZeros().scale() > debitScale
                || fx.creditAmount().stripTrailingZeros().scale() > creditScale) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "FX_SCALE");
        }
        // The credit is the debit times the rate, rounded DOWN to the credit currency's minor unit (in the bank's
        // favour, so converting back and forth cannot gain). It must match exactly, with no tolerance.
        BigDecimal expected = movement.amount().multiply(fx.rate()).setScale(creditScale, RoundingMode.DOWN);
        if (expected.signum() == 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "FX_AMOUNT_TOO_SMALL");
        }
        if (fx.creditAmount().compareTo(expected) != 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "FX_RATE_MISMATCH");
        }
    }

    /** Minor-unit digits the ledger can store: 0 to 2. A currency with three (KWD) cannot be settled. */
    private static int minorUnits(String currency) {
        int digits;
        try {
            digits = java.util.Currency.getInstance(currency).getDefaultFractionDigits();
        } catch (IllegalArgumentException unknown) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "FX_SCALE");
        }
        if (digits < 0 || digits > 2) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "FX_SCALE");
        }
        return digits;
    }

    public BigDecimal held(long accountId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0) FROM accounts_service.movement_reservations
                WHERE state = 'RESERVED' AND from_account_id = ?
                """, BigDecimal.class, accountId);
    }

    /** What can be spent now: the balance, plus the credit limit of a credit card, minus what is already held. */
    public BigDecimal available(Account account) {
        BigDecimal credit = account.isCreditCard() ? account.getCreditLimit() : BigDecimal.ZERO;
        return account.getBalance().add(credit).subtract(held(account.getId()));
    }

    private BigDecimal pendingCredits(long accountId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(COALESCE(credit_amount, amount)), 0) FROM accounts_service.movement_reservations
                WHERE state = 'RESERVED' AND to_account_id = ?
                """, BigDecimal.class, accountId);
    }

    void applyPosting(Account account, UUID operation, BigDecimal delta, String source, String description) {
        BigDecimal next = account.getBalance().add(delta).setScale(2, RoundingMode.UNNECESSARY);
        // A card's limit was checked when the spend was reserved. Interest and fees may take it past the limit.
        if ((next.signum() < 0 && !account.isCreditCard()) || next.precision() > 19) {
            throw conflict("Posted balance is outside the supported range");
        }
        account.setBalance(next);
        writePostingRow(account, operation, delta, source, description);
    }

    /**
     * Balance change that is not a movement between customers (opening deposit, admin overwrite): writes the
     * account posting and a balanced journal against the counter-account implied by the source.
     */
    void recordPosting(Account account, UUID operation, BigDecimal delta, String source) {
        if (delta.signum() != 0) {
            writePostingRow(account, operation, delta, source, null);
            GlAccount counter = "OPENING".equals(source) ? GlAccount.CLEARING_NOSTRO : GlAccount.SUSPENSE;
            ledger.postSingleLeg(operation, source, account.getId(), account.getCurrency(), delta, counter,
                    ledger.businessDate(), null);
        }
    }

    /** Applies a system-originated balance change (interest, fees) with its account posting and journal. */
    public long applySystemPosting(Account account, UUID operation, BigDecimal delta, String source,
                                   GlAccount counter, LocalDate businessDate, String description) {
        applyPosting(account, operation, delta, source, description);
        return ledger.postSingleLeg(operation, source, account.getId(), account.getCurrency(), delta, counter,
                businessDate, description);
    }

    private void writePostingRow(Account account, UUID operation, BigDecimal delta, String source,
                                 String description) {
        if (delta.signum() != 0) {
            jdbc.update("""
                    INSERT INTO accounts_service.account_postings
                        (account_id, operation_id, currency, amount, balance_after, source, user_id, description)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, account.getId(), operation, account.getCurrency(), delta, account.getBalance(),
                    source, account.getUserId(), description);
        }
    }

    // Call while holding the account row lock.
    public void assertUnreserved(long accountId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM accounts_service.movement_reservations
                WHERE state = 'RESERVED' AND (from_account_id = ? OR to_account_id = ?)
                """, Integer.class, accountId, accountId);
        if (count != null && count > 0) {
            throw conflict("Account has a pending movement");
        }
    }

    /**
     * Call while holding the account row lock before closing an account. Interest that would be posted at the
     * next month end must not be stranded on a closed account; amounts below the currency's smallest unit are
     * forfeited at closure.
     */
    public void assertNoPostableInterest(Account account) {
        BigDecimal accrued = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0) FROM accounts_service.interest_accruals
                WHERE account_id = ? AND posted_entry_id IS NULL
                """, BigDecimal.class, account.getId());
        BigDecimal carried = jdbc.query("SELECT residue FROM accounts_service.interest_carry WHERE account_id = ?",
                (rs, row) -> rs.getBigDecimal(1), account.getId()).stream().findFirst().orElse(BigDecimal.ZERO);
        if (accrued.add(carried).setScale(LedgerCurrency.scale(account.getCurrency()), RoundingMode.DOWN).signum() > 0) {
            throw conflict("Account has accrued interest that is not yet posted");
        }
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }
}
