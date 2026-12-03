package com.banking.accountsservice.ledger;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InterestCalculatorTest {

    @Test
    void usesActualOver365DayCount() {
        // 1000 * 3.65% / 365 = 0.10 a day exactly.
        assertEquals(new BigDecimal("0.10000000"),
                InterestCalculator.accrue(new BigDecimal("1000.00"), new BigDecimal("0.0365"), 1));
        assertEquals(new BigDecimal("0.30000000"),
                InterestCalculator.accrue(new BigDecimal("1000.00"), new BigDecimal("0.0365"), 3));
    }

    @Test
    void doesNotUseLeapYearDenominator() {
        // ACT/365 regardless of year length: a full 366-day leap year earns slightly more than the nominal rate.
        assertEquals(new BigDecimal("36.60000000"),
                InterestCalculator.accrue(new BigDecimal("1000.00"), new BigDecimal("0.0365"), 366));
    }

    @Test
    void accrualKeepsSubCentPrecisionAndRoundsOnceHalfEven() {
        // 100.00 * 0.04 / 365 = 0.010958904109...
        assertEquals(new BigDecimal("0.01095890"),
                InterestCalculator.accrue(new BigDecimal("100.00"), new BigDecimal("0.04"), 1));
        // 1.00 * 0.0365 / 365 = 0.0001 exactly.
        assertEquals(new BigDecimal("0.00010000"),
                InterestCalculator.accrue(new BigDecimal("1.00"), new BigDecimal("0.0365"), 1));
    }

    @Test
    void postableAmountRoundsDownToTheCurrencyUnit() {
        assertEquals(new BigDecimal("0.12"), InterestCalculator.toPostable(new BigDecimal("0.12999999"), 2));
        assertEquals(new BigDecimal("0.02"), InterestCalculator.toPostable(new BigDecimal("0.02500000"), 2));
        assertEquals(new BigDecimal("0.00"), InterestCalculator.toPostable(new BigDecimal("0.00999999"), 2));
        // Whole-unit currencies (JPY) post whole units only.
        assertEquals(new BigDecimal("12"), InterestCalculator.toPostable(new BigDecimal("12.99999999"), 0));
        assertEquals(new BigDecimal("0.00999999"),
                new BigDecimal("0.00999999").subtract(InterestCalculator.toPostable(new BigDecimal("0.00999999"), 2)),
                "the residue is what remains after posting");
    }

    @Test
    void currencyScaleComesFromTheJdkCurrencyData() {
        assertEquals(2, LedgerCurrency.scale("USD"));
        assertEquals(0, LedgerCurrency.scale("JPY"));
        assertEquals(2, LedgerCurrency.scale("XXX"));
        assertEquals(2, LedgerCurrency.scale("BHD")); // three decimals, limited to what the ledger stores
    }

    @Test
    void accrualTieBreaksToEvenAtEightPlaces() {
        // 0.01 * 0.0001825 / 365 = 0.000000005 exactly: a tie at the 8th place rounds to the even digit (0).
        assertEquals(new BigDecimal("0.00000000"),
                InterestCalculator.accrue(new BigDecimal("0.01"), new BigDecimal("0.0001825"), 1));
        // 0.03 * 0.0001825 / 365 = 0.000000015 exactly: the tie rounds up to the even digit (2).
        assertEquals(new BigDecimal("0.00000002"),
                InterestCalculator.accrue(new BigDecimal("0.03"), new BigDecimal("0.0001825"), 1));
    }

    @Test
    void monthOfDailyAccrualsMatchesSinglePostedAmount() {
        BigDecimal total = BigDecimal.ZERO;
        for (int day = 0; day < 31; day++) {
            total = total.add(InterestCalculator.accrue(new BigDecimal("2500.00"), new BigDecimal("0.025"), 1));
        }
        // 2500 * 2.5% * 31 / 365 = 5.30821918 -> 5.30 posted, 0.00821918 carried
        assertEquals(new BigDecimal("5.30"), InterestCalculator.toPostable(total, 2));
    }

    @Test
    void rejectsInvalidInputs() {
        assertThrows(IllegalArgumentException.class,
                () -> InterestCalculator.accrue(new BigDecimal("-1.00"), new BigDecimal("0.01"), 1));
        assertThrows(IllegalArgumentException.class,
                () -> InterestCalculator.accrue(BigDecimal.TEN, new BigDecimal("-0.01"), 1));
        assertThrows(IllegalArgumentException.class,
                () -> InterestCalculator.accrue(BigDecimal.TEN, new BigDecimal("0.01"), 0));
    }
}
