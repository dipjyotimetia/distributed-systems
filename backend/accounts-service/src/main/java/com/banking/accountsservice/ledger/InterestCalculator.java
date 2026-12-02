package com.banking.accountsservice.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Interest arithmetic: ACT/365 day count, HALF_EVEN rounding. */
public final class InterestCalculator {
    /** Accruals are kept at 8 decimal places so that sub-cent daily amounts are not lost before posting. */
    public static final int ACCRUAL_SCALE = 8;
    private static final BigDecimal DAYS_IN_YEAR = BigDecimal.valueOf(365);

    private InterestCalculator() {}

    /** balance * annualRate * days / 365, rounded once (HALF_EVEN) to {@link #ACCRUAL_SCALE} places. */
    public static BigDecimal accrue(BigDecimal balance, BigDecimal annualRate, int days) {
        if (balance.signum() < 0 || annualRate.signum() < 0 || days < 1) {
            throw new IllegalArgumentException("Interest inputs must be non-negative and days positive");
        }
        return balance.multiply(annualRate).multiply(BigDecimal.valueOf(days))
                .divide(DAYS_IN_YEAR, ACCRUAL_SCALE, RoundingMode.HALF_EVEN);
    }

    /** Rounds an accrued total to money precision (HALF_EVEN). */
    public static BigDecimal toMoney(BigDecimal accrued) {
        return accrued.setScale(2, RoundingMode.HALF_EVEN);
    }
}
