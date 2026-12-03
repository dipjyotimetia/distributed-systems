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

    /** {@code amount * rate} rounded HALF_EVEN to the target currency's minor unit. */
    public static BigDecimal convert(BigDecimal amount, BigDecimal rate, String targetCurrency) {
        return amount.multiply(rate).setScale(exponent(targetCurrency), RoundingMode.HALF_EVEN);
    }
}
