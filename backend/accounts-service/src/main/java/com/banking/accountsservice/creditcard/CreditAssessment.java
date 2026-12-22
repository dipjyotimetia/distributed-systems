package com.banking.accountsservice.creditcard;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * How much credit a customer can afford. ASIC's Credit (Unsuitability - Credit Cards) Instrument 2018/753 has
 * lenders assume that the whole limit is repaid within three years, so the largest limit is the loan that the
 * customer's monthly surplus would pay off in 36 equal repayments at the card's own rate.
 */
public final class CreditAssessment {
    private static final int MONTHS = 36;
    private static final BigDecimal STEP = new BigDecimal("100");

    private CreditAssessment() {}

    /** Rounded down to whole hundreds, never above the largest limit offered. Zero when nothing is left over. */
    public static BigDecimal affordableLimit(BigDecimal monthlyIncome, BigDecimal monthlyExpenses, CreditCardProperties terms) {
        BigDecimal surplus = monthlyIncome.subtract(monthlyExpenses);
        if (surplus.signum() <= 0) {
            return BigDecimal.ZERO.setScale(2);
        }
        BigDecimal rate = terms.annualRate().divide(BigDecimal.valueOf(12), MathContext.DECIMAL64);
        BigDecimal discount = BigDecimal.ONE.divide(BigDecimal.ONE.add(rate).pow(MONTHS, MathContext.DECIMAL64), MathContext.DECIMAL64);
        BigDecimal limit = surplus.multiply(BigDecimal.ONE.subtract(discount)).divide(rate, MathContext.DECIMAL64);
        return limit.divide(STEP, 0, RoundingMode.DOWN).multiply(STEP).min(terms.maxLimit()).setScale(2, RoundingMode.DOWN);
    }
}
