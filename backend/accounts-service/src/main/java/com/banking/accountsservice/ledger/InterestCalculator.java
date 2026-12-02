package com.banking.accountsservice.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Interest arithmetic: ACT/365F (actual days over a fixed 365-day year, also in leap years), HALF_EVEN accrual rounding. */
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

    /**
     * The part of an accrued total that can be posted: rounded DOWN to the currency's smallest unit. The
     * remainder (the residue) is not lost: the caller carries it into the next posting.
     */
    public static BigDecimal toPostable(BigDecimal accrued, int currencyScale) {
        return accrued.setScale(currencyScale, RoundingMode.DOWN);
    }
}
