package com.banking.accountsservice.creditcard;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CreditAssessmentTest {
    private static final CreditCardProperties TERMS = new CreditCardProperties(new BigDecimal("0.1999"),
            new BigDecimal("1000"), new BigDecimal("20000"), new BigDecimal("25"), new BigDecimal("0.02"),
            new BigDecimal("20"), 25);

    private static String limit(String income, String expenses) {
        return CreditAssessment.affordableLimit(new BigDecimal(income), new BigDecimal(expenses), TERMS).toPlainString();
    }

    @Test
    void theLimitIsTheLoanTheSurplusRepaysInThreeYears() {
        // 100 a month for 36 months at 19.99% repays 2,691; rounded down to a whole hundred.
        assertEquals("2600.00", limit("3100", "3000"));
        assertEquals("20000.00", limit("9000", "3000"));
    }

    @Test
    void noSurplusMeansNoCredit() {
        assertEquals("0.00", limit("3000", "3000"));
        assertEquals("0.00", limit("2000", "3000"));
    }
}
