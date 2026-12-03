package com.banking.accountsservice.grpc;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LedgerSecretsTest {
    @Test
    void secretsShorterThan32BytesAreRefused() {
        assertThrows(IllegalStateException.class, () -> LedgerGrpcService.requireStrong("k", null));
        assertThrows(IllegalStateException.class, () -> LedgerGrpcService.requireStrong("k", ""));
        assertThrows(IllegalStateException.class, () -> LedgerGrpcService.requireStrong("k", "x".repeat(31)));
        assertDoesNotThrow(() -> LedgerGrpcService.requireStrong("k", "x".repeat(32)));
    }

    @Test
    void lengthIsMeasuredInUtf8Bytes() {
        // 16 two-byte characters are 32 bytes; 16 ASCII characters are not.
        assertDoesNotThrow(() -> LedgerGrpcService.requireStrong("k", "é".repeat(16)));
        assertThrows(IllegalStateException.class, () -> LedgerGrpcService.requireStrong("k", "e".repeat(16)));
    }
}
