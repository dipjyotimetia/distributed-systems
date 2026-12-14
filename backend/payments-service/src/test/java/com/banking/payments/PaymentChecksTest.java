package com.banking.payments;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaymentChecksTest {
    @Test
    void alwaysScreensTheDestinationAndAlsoTheCreditorName() {
        assertEquals(List.of("033001654321", "Alice & Sons"), PaymentChecks.screenTerms("Alice & Sons", "033001654321"));
        assertEquals(List.of("SCREEN000001", "Bob"), PaymentChecks.screenTerms("  Bob ", "SCREEN000001"));
        assertEquals(List.of("SCREEN000001"), PaymentChecks.screenTerms("", "SCREEN000001"));
        assertEquals(List.of("SCREEN000001"), PaymentChecks.screenTerms(null, "SCREEN000001"));
        assertEquals("Bob", PaymentStore.Instruction.normalizeCreditorName("  Bob  "));
        assertEquals("", PaymentStore.Instruction.normalizeCreditorName("NOTPROVIDED"));
        assertThrows(IllegalArgumentException.class, () -> PaymentStore.Instruction.normalizeCreditorName("a\nb"));
    }

    @Test
    void aCreditorNameDoesNotClearAListedDestination() throws Exception {
        try (var stubs = new ScreeningStubs()) {
            assertFalse(stubs.checks().approved(71, 10, 25, "SCREEN000001", null, "Bob"));
            assertTrue(stubs.searched().contains("SCREEN000001"), stubs.searched().toString());
        }
    }

    @Test
    void aListedCreditorNameDeclinesAndAClearPaymentScreensBoth() throws Exception {
        try (var stubs = new ScreeningStubs()) {
            assertFalse(stubs.checks().approved(71, 10, 25, "DEST00000001", null, "Listed Person"));
            assertTrue(stubs.checks().approved(71, 10, 25, "033001654321", null, "Alice & Sons"));
            assertTrue(stubs.searched().containsAll(List.of("DEST00000001", "Listed Person", "033001654321", "Alice & Sons")),
                    stubs.searched().toString());
            assertFalse(stubs.checks().approved(71, 10, 25, "SCREEN000001", null, ""));
        }
    }

    @Test
    void aFourDigitCategoryReplacesTheConfiguredDefault() {
        assertEquals("5411", PaymentChecks.category("5411", "4829"));
        assertEquals("4829", PaymentChecks.category("", "4829"));
        assertEquals("4829", PaymentChecks.category(null, "4829"));
        assertEquals("4829", PaymentChecks.category("54", "4829"));
    }
}
