package com.banking.payments;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaymentChecksTest {
    @Test
    void screensTheCreditorNameAndOtherwiseTheDestination() {
        assertEquals("Alice & Sons", PaymentChecks.screenTerm("Alice & Sons", "033001654321"));
        assertEquals("SCREEN000001", PaymentChecks.screenTerm("", "SCREEN000001"));
        assertEquals("SCREEN000001", PaymentChecks.screenTerm(null, "SCREEN000001"));
        assertEquals("Bob", PaymentStore.Instruction.normalizeCreditorName("  Bob  "));
        assertEquals("", PaymentStore.Instruction.normalizeCreditorName("NOTPROVIDED"));
        assertThrows(IllegalArgumentException.class, () -> PaymentStore.Instruction.normalizeCreditorName("a\nb"));
    }
}
