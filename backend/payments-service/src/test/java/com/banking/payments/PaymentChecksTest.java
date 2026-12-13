package com.banking.payments;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PaymentChecksTest {
    @Test
    void aFourDigitCategoryReplacesTheConfiguredDefault() {
        assertEquals("5411", PaymentChecks.category("5411", "4829"));
        assertEquals("4829", PaymentChecks.category("", "4829"));
        assertEquals("4829", PaymentChecks.category(null, "4829"));
        assertEquals("4829", PaymentChecks.category("54", "4829"));
    }
}
