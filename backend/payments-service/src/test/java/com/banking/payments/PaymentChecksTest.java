package com.banking.payments;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PaymentChecksTest {
    @Test
    void aFraudDenialKeepsTheScreenerReason() {
        assertEquals("SCREENING_DENIED", PaymentChecks.auditReason("  "));
        assertEquals("SCREENING_DENIED", PaymentChecks.auditReason(null));
        assertEquals("SCREENING_DENIED: Amount exceeds limit", PaymentChecks.auditReason(" Amount exceeds limit "));
        assertEquals("SCREENING_DENIED: " + "x".repeat(200), PaymentChecks.auditReason("x".repeat(240)));
    }
}
