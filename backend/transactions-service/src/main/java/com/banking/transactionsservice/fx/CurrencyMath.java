package com.banking.transactionsservice.fx;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;

/** Currency-aware rounding. Minor-unit exponents come from ISO 4217 (JPY 0, AUD 2, KWD 3). */
public final class CurrencyMath {
    private CurrencyMath() {}

    /** @throws IllegalArgumentException for an unknown or non-circulating-currency code */
    public static int exponent(String currencyCode) {
        int digits = Currency.getInstance(currencyCode).getDefaultFractionDigits();
        if (digits < 0) {
            throw new IllegalArgumentException("Currency has no minor unit: " + currencyCode);
        }
        return digits;
    }

    /**
     * Exact decimal text of an amount in the currency's minor unit (the column keeps four decimals, so a
     * reloaded 9801.0000 reads as 9801 for JPY).
     */
    public static String format(BigDecimal amount, String currency) {
        return amount.setScale(exponent(currency), RoundingMode.HALF_EVEN).toPlainString();
    }

    /**
     * The amount a customer receives: {@code amount * rate} rounded DOWN to the target currency's minor unit,
     * so rounding always favours the bank. HALF_EVEN would let a customer gain by converting back and forth
     * (1 JPY to 0.01 USD to 2 JPY). The ledger recomputes the credit with this same rule and requires an exact
     * match.
     */
    public static BigDecimal convert(BigDecimal amount, BigDecimal rate, String targetCurrency) {
        return amount.multiply(rate).setScale(exponent(targetCurrency), RoundingMode.DOWN);
    }

    /** Nearest-minor-unit conversion for reporting and limit accounting, where no money moves. */
    public static BigDecimal convertNearest(BigDecimal amount, BigDecimal rate, String targetCurrency) {
        return amount.multiply(rate).setScale(exponent(targetCurrency), RoundingMode.HALF_EVEN);
    }

    /** True when the amount has no more decimals than the currency's minor unit (trailing zeros ignored). */
    public static boolean fitsMinorUnit(BigDecimal amount, String currency) {
        return amount.stripTrailingZeros().scale() <= exponent(currency);
    }
}
