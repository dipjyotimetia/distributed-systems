package com.banking.transactionsservice.grpc;

import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.fx.CurrencyMath;

import java.math.BigDecimal;

/**
 * Converts a stored transaction amount to integer minor units for the query API.
 * The amount is the source leg ({@code amount} column, in the source account's
 * currency); a transaction without a recorded source currency is stated in the
 * configured limit currency, the same rule limits use. No floating point.
 */
final class TransactionAmounts {
    /** minorUnits 0 with an empty currency means "no authoritative amount". */
    record Amount(long minorUnits, String currency) {
        static final Amount UNKNOWN = new Amount(0, "");
    }

    private TransactionAmounts() {}

    static Amount of(Transaction transaction, String defaultCurrency) {
        BigDecimal amount = transaction.getAmount();
        String currency = transaction.getSourceCurrency() != null ? transaction.getSourceCurrency() : defaultCurrency;
        if (amount == null || currency == null || amount.signum() <= 0) {
            return Amount.UNKNOWN;
        }
        try {
            long minor = amount.movePointRight(CurrencyMath.exponent(currency)).longValueExact();
            return minor > 0 ? new Amount(minor, currency) : Amount.UNKNOWN;
        } catch (ArithmeticException | IllegalArgumentException finerThanMinorUnit) {
            // Not representable exactly in this currency's minor unit: say nothing rather than round.
            return Amount.UNKNOWN;
        }
    }
}
