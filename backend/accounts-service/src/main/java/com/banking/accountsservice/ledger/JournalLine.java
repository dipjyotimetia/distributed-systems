package com.banking.accountsservice.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/** One leg of a journal entry. Customer legs carry the account id and must sit on a control account. */
public record JournalLine(GlAccount gl, Long customerAccountId, Side side, String currency, BigDecimal amount) {
    public JournalLine {
        Objects.requireNonNull(gl, "gl");
        Objects.requireNonNull(side, "side");
        if (currency == null || !currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Invalid journal currency");
        }
        if (gl.isControl() != (customerAccountId != null)) {
            throw new IllegalArgumentException("Customer legs must be on a control account and carry an account id");
        }
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("Journal line amount must be positive");
        }
        amount = amount.setScale(2, RoundingMode.UNNECESSARY);
        if (amount.precision() > 19) {
            throw new IllegalArgumentException("Journal line amount is out of range");
        }
    }

    public static JournalLine gl(GlAccount gl, Side side, String currency, BigDecimal amount) {
        return new JournalLine(gl, null, side, currency, amount);
    }

    public static JournalLine customer(long accountId, Side side, String currency, BigDecimal amount) {
        return new JournalLine(GlAccount.CUSTOMER_DEPOSITS, accountId, side, currency, amount);
    }

    public static JournalLine creditCard(long accountId, Side side, String currency, BigDecimal amount) {
        return new JournalLine(GlAccount.CARD_RECEIVABLES, accountId, side, currency, amount);
    }

    /** Signed contribution to debits minus credits. */
    public BigDecimal signed() {
        return side == Side.DEBIT ? amount : amount.negate();
    }
}
