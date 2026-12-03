package com.banking.transactionsservice.mandates;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MandateSignerTest {
    private static final UUID ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private final MandateSigner signer = new MandateSigner("unit-test-movement-secret-0123456789abcdef");

    private static MandateTerms terms() {
        return new MandateTerms(ID, 42, 7, List.of(30L, 20L, 10L), "AUD", new BigDecimal("100.0000"),
                new BigDecimal("500.0000"), 5, new BigDecimal("50.0000"), NOW.plusSeconds(3600));
    }

    @Test
    void canonicalFormIsTheSpecifiedOneWithSortedPayees() {
        assertEquals("v1|11111111-2222-3333-4444-555555555555|42|7|10,20,30|AUD|100.0000|500.0000|5|50.0000|"
                + NOW.plusSeconds(3600).getEpochSecond(), terms().canonical());
        var noStepUp = new MandateTerms(ID, 42, 7, List.of(10L), "AUD", new BigDecimal("1"), new BigDecimal("1"), 1,
                null, NOW);
        assertTrue(noStepUp.canonical().contains("|1.0000|1.0000|1|-|"));
    }

    @Test
    void signatureIsHexHmacAndStable() {
        String signature = signer.sign(terms());
        assertEquals(64, signature.length());
        assertTrue(signature.matches("[0-9a-f]{64}"));
        assertEquals(signature, signer.sign(terms()));
        // A different secret gives a different key, hence a different signature.
        assertNotEquals(signature, new MandateSigner("another-movement-secret-0123456789abcdef").sign(terms()));
    }

    @Test
    void anyChangeToTheTermsInvalidatesTheSignature() {
        String signature = signer.sign(terms());
        assertTrue(signer.verify(terms(), signature));
        var t = terms();
        assertFalse(signer.verify(new MandateTerms(t.id(), t.userId(), t.fromAccountId(), t.payeeAccountIds(), t.currency(),
                t.maxAmountPerPayment(), new BigDecimal("500.0001"), t.maxUses(), t.stepUpThreshold(), t.validUntil()), signature));
        assertFalse(signer.verify(new MandateTerms(t.id(), t.userId(), t.fromAccountId(), List.of(10L, 20L, 30L, 99L), t.currency(),
                t.maxAmountPerPayment(), t.maxTotalAmount(), t.maxUses(), t.stepUpThreshold(), t.validUntil()), signature));
        assertFalse(signer.verify(new MandateTerms(t.id(), t.userId(), t.fromAccountId(), t.payeeAccountIds(), t.currency(),
                t.maxAmountPerPayment(), t.maxTotalAmount(), t.maxUses(), null, t.validUntil()), signature));
        assertFalse(signer.verify(new MandateTerms(t.id(), t.userId(), t.fromAccountId(), t.payeeAccountIds(), t.currency(),
                t.maxAmountPerPayment(), t.maxTotalAmount(), t.maxUses(), t.stepUpThreshold(), t.validUntil().plusSeconds(1)), signature));
        assertFalse(signer.verify(terms(), null));
        assertFalse(signer.verify(terms(), "00".repeat(32)));
        assertFalse(signer.verify(terms(), signature.toUpperCase()));
    }

    @Test
    void secretIsRequired() {
        assertThrows(IllegalStateException.class, () -> new MandateSigner(""));
        assertThrows(IllegalStateException.class, () -> new MandateSigner(null));
    }

    @Test
    void secretShorterThan32BytesIsRejected() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new MandateSigner("x".repeat(31)));
        assertTrue(e.getMessage().contains("at least 32 bytes"));
        new MandateSigner("x".repeat(32));
    }

    @Test
    void confirmationTokenIsBoundToEveryField() {
        BigDecimal amount = new BigDecimal("75.00");
        Instant exp = NOW.plusSeconds(300);
        String token = signer.issueConfirmation(ID, 42, 20, amount, "run-1", exp);
        assertTrue(signer.verifyConfirmation(token, ID, 42, 20, amount, "run-1", NOW));
        // Amount compares by value, not by the caller's formatting.
        assertTrue(signer.verifyConfirmation(token, ID, 42, 20, new BigDecimal("75"), "run-1", NOW));
        assertFalse(signer.verifyConfirmation(token, UUID.randomUUID(), 42, 20, amount, "run-1", NOW));
        assertFalse(signer.verifyConfirmation(token, ID, 43, 20, amount, "run-1", NOW));
        assertFalse(signer.verifyConfirmation(token, ID, 42, 21, amount, "run-1", NOW));
        assertFalse(signer.verifyConfirmation(token, ID, 42, 20, new BigDecimal("75.01"), "run-1", NOW));
        assertFalse(signer.verifyConfirmation(token, ID, 42, 20, amount, "run-2", NOW));
        // Expired: valid strictly before exp.
        assertFalse(signer.verifyConfirmation(token, ID, 42, 20, amount, "run-1", exp));
        assertTrue(signer.verifyConfirmation(token, ID, 42, 20, amount, "run-1", exp.minusSeconds(1)));
    }

    @Test
    void forgedOrMalformedTokensAreRefused() {
        String token = signer.issueConfirmation(ID, 42, 20, new BigDecimal("75"), "run-1", NOW.plusSeconds(300));
        String[] parts = token.split("\\.");
        // A payload re-encoded with a different amount but the old signature.
        String forgedPayload = new String(Base64.getUrlDecoder().decode(parts[0])).replace("75.0000", "7500.0000");
        String forged = Base64.getUrlEncoder().withoutPadding().encodeToString(forgedPayload.getBytes()) + "." + parts[1];
        assertFalse(signer.verifyConfirmation(forged, ID, 42, 20, new BigDecimal("7500"), "run-1", NOW));
        // Signed by a different key.
        String other = new MandateSigner("another-movement-secret-0123456789abcdef").issueConfirmation(ID, 42, 20, new BigDecimal("75"), "run-1", NOW.plusSeconds(300));
        assertFalse(signer.verifyConfirmation(other, ID, 42, 20, new BigDecimal("75"), "run-1", NOW));
        for (String bad : new String[]{null, "", ".", "abc", "a.b.c", parts[0] + ".", "." + parts[1], "!!!." + parts[1], parts[0] + ".!!!"}) {
            assertFalse(signer.verifyConfirmation(bad, ID, 42, 20, new BigDecimal("75"), "run-1", NOW), String.valueOf(bad));
        }
    }
}
