package com.banking.transactionsservice.mandates;

import com.banking.transactionsservice.mandates.MandatePolicy.Payment;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MandatePolicyTest {
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");

    private static BigDecimal d(String value) {
        return new BigDecimal(value).setScale(4);
    }

    private static MandateRow mandate(String status, String used, int count) {
        var terms = new MandateTerms(UUID.randomUUID(), 42, 7, List.of(10L, 20L), "AUD", d("100"), d("250"), 3, d("50"),
                NOW.plusSeconds(3600));
        return new MandateRow(terms, "groceries", status, d(used), count, "sig", NOW, null);
    }

    private static Payment pay(long to, String amount, String currency, boolean token, boolean confirmed) {
        return new Payment(to, d(amount), currency, token, confirmed);
    }

    private static void assertRefused(Optional<MandatePolicy.Refusal> result, HttpStatus status, String code) {
        assertTrue(result.isPresent(), "expected " + code);
        assertEquals(status, result.get().status());
        assertEquals(code, result.get().code());
    }

    @Test
    void allowedPaymentPasses() {
        assertTrue(MandatePolicy.check(mandate("ACTIVE", "0", 0), true, pay(10, "40", "AUD", false, false), NOW).isEmpty());
        // Exactly at every cap, and exactly at the step-up threshold, is allowed.
        assertTrue(MandatePolicy.check(mandate("ACTIVE", "150", 2), true, pay(20, "100", "AUD", true, true), NOW).isEmpty());
        assertTrue(MandatePolicy.check(mandate("ACTIVE", "0", 0), true, pay(10, "50", "AUD", false, false), NOW).isEmpty());
    }

    @Test
    void eachRefusalHasTheSpecifiedStatusAndCode() {
        assertRefused(MandatePolicy.check(mandate("ACTIVE", "0", 0), false, pay(10, "1", "AUD", false, false), NOW),
                HttpStatus.CONFLICT, "MANDATE_TAMPERED");
        assertRefused(MandatePolicy.check(mandate("ACTIVE", "0", 0), true, pay(10, "1", "AUD", false, false), NOW.plusSeconds(3600)),
                HttpStatus.CONFLICT, "MANDATE_EXPIRED");
        assertRefused(MandatePolicy.check(mandate("REVOKED", "0", 0), true, pay(10, "1", "AUD", false, false), NOW),
                HttpStatus.CONFLICT, "MANDATE_INACTIVE");
        assertRefused(MandatePolicy.check(mandate("EXHAUSTED", "0", 0), true, pay(10, "1", "AUD", false, false), NOW),
                HttpStatus.CONFLICT, "MANDATE_INACTIVE");
        assertRefused(MandatePolicy.check(mandate("ACTIVE", "0", 0), true, pay(99, "1", "AUD", false, false), NOW),
                HttpStatus.UNPROCESSABLE_ENTITY, "MANDATE_PAYEE_NOT_ALLOWED");
        assertRefused(MandatePolicy.check(mandate("ACTIVE", "0", 0), true, pay(10, "1", "USD", false, false), NOW),
                HttpStatus.UNPROCESSABLE_ENTITY, "MANDATE_CURRENCY_MISMATCH");
        assertRefused(MandatePolicy.check(mandate("ACTIVE", "0", 0), true, pay(10, "100.0001", "AUD", true, true), NOW),
                HttpStatus.UNPROCESSABLE_ENTITY, "MANDATE_AMOUNT_EXCEEDED");
        assertRefused(MandatePolicy.check(mandate("ACTIVE", "150.0001", 1), true, pay(10, "100", "AUD", true, true), NOW),
                HttpStatus.UNPROCESSABLE_ENTITY, "MANDATE_TOTAL_EXCEEDED");
        assertRefused(MandatePolicy.check(mandate("ACTIVE", "0", 3), true, pay(10, "1", "AUD", false, false), NOW),
                HttpStatus.CONFLICT, "MANDATE_USES_EXHAUSTED");
        assertRefused(MandatePolicy.check(mandate("ACTIVE", "0", 0), true, pay(10, "50.0001", "AUD", false, false), NOW),
                HttpStatus.PRECONDITION_REQUIRED, "MANDATE_STEP_UP_REQUIRED");
        assertRefused(MandatePolicy.check(mandate("ACTIVE", "0", 0), true, pay(10, "50.0001", "AUD", true, false), NOW),
                HttpStatus.UNPROCESSABLE_ENTITY, "MANDATE_CONFIRMATION_INVALID");
        assertTrue(MandatePolicy.check(mandate("ACTIVE", "0", 0), true, pay(10, "50.0001", "AUD", true, true), NOW).isEmpty());
    }

    @Test
    void checksRunInTheSpecifiedOrder() {
        // Tamper beats everything, expiry beats status, status beats payee, payee beats currency, currency beats amount.
        var revokedAndExpired = mandate("REVOKED", "0", 0);
        assertRefused(MandatePolicy.check(revokedAndExpired, true, pay(99, "999", "USD", false, false), NOW.plusSeconds(7200)),
                HttpStatus.CONFLICT, "MANDATE_EXPIRED");
        assertRefused(MandatePolicy.check(revokedAndExpired, false, pay(99, "999", "USD", false, false), NOW.plusSeconds(7200)),
                HttpStatus.CONFLICT, "MANDATE_TAMPERED");
        assertRefused(MandatePolicy.check(revokedAndExpired, true, pay(99, "999", "USD", false, false), NOW),
                HttpStatus.CONFLICT, "MANDATE_INACTIVE");
        var active = mandate("ACTIVE", "0", 3);
        assertRefused(MandatePolicy.check(active, true, pay(99, "999", "USD", false, false), NOW),
                HttpStatus.UNPROCESSABLE_ENTITY, "MANDATE_PAYEE_NOT_ALLOWED");
        assertRefused(MandatePolicy.check(active, true, pay(10, "999", "USD", false, false), NOW),
                HttpStatus.UNPROCESSABLE_ENTITY, "MANDATE_CURRENCY_MISMATCH");
        assertRefused(MandatePolicy.check(active, true, pay(10, "999", "AUD", false, false), NOW),
                HttpStatus.UNPROCESSABLE_ENTITY, "MANDATE_AMOUNT_EXCEEDED");
        // Amount ok, total ok, uses exhausted beats the missing step-up.
        assertRefused(MandatePolicy.check(active, true, pay(10, "60", "AUD", false, false), NOW),
                HttpStatus.CONFLICT, "MANDATE_USES_EXHAUSTED");
    }

    @Test
    void noStepUpThresholdMeansNever() {
        var terms = new MandateTerms(UUID.randomUUID(), 42, 7, List.of(10L), "AUD", d("100"), d("250"), 3, null, NOW.plusSeconds(60));
        var open = new MandateRow(terms, "p", "ACTIVE", d("0"), 0, "sig", NOW, null);
        assertTrue(MandatePolicy.check(open, true, pay(10, "100", "AUD", false, false), NOW).isEmpty());
        assertFalse(MandatePolicy.needsStepUp(terms, d("100")));
    }

    @Test
    void capReachedMarksExhaustion() {
        var terms = mandate("ACTIVE", "0", 0).terms();
        assertFalse(MandatePolicy.reachesCap(terms, d("249.9999"), 2));
        assertTrue(MandatePolicy.reachesCap(terms, d("250"), 2));
        assertTrue(MandatePolicy.reachesCap(terms, d("10"), 3));
    }

    @Test
    void effectiveStatusReportsExpiryWithoutPersisting() {
        var row = mandate("ACTIVE", "0", 0);
        assertEquals("ACTIVE", row.effectiveStatus(NOW));
        assertEquals("EXPIRED", row.effectiveStatus(NOW.plusSeconds(3600)));
        assertEquals("REVOKED", mandate("REVOKED", "0", 0).effectiveStatus(NOW.plusSeconds(9999)));
    }

    @Test
    void decimalsAreStrict() {
        assertEquals(d("12.5"), MandatePolicy.parseDecimal("12.5").orElseThrow());
        assertEquals(d("0"), MandatePolicy.parseDecimal("0").orElseThrow());
        for (String bad : new String[]{null, "", "-1", "+1", "1e3", "1.23456", ".5", "5.", " 5", "1,5", "NaN",
                "1234567890123456"}) {
            assertTrue(MandatePolicy.parseDecimal(bad).isEmpty(), String.valueOf(bad));
        }
    }

    private static Optional<String> validate(Long from, List<Long> payees, String currency, String per, String total,
                                             Integer uses, String stepUp, Instant until, String purpose) {
        return MandatePolicy.validateNew(from, payees, currency, per, total, uses, stepUp, until, purpose, NOW);
    }

    @Test
    void newMandateRules() {
        Instant ok = NOW.plusSeconds(86400);
        assertTrue(validate(7L, List.of(1L, 2L), "AUD", "10", "100", 5, "5", ok, "rent").isEmpty());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "10", 1, null, ok, "x").isEmpty());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "10", 1000, "0", ok, "x").isEmpty());
        assertTrue(validate(null, List.of(1L), "AUD", "10", "100", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(), "AUD", "10", "100", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, null, "AUD", "10", "100", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, java.util.stream.LongStream.rangeClosed(100, 120).boxed().toList(), "AUD", "10", "100", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L, 1L), "AUD", "10", "100", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L, 7L), "AUD", "10", "100", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "aud", "10", "100", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "ZZZ", "10", "100", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "0", "100", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "9.99", 5, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "100", 0, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "100", 1001, null, ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "100", 5, "-1", ok, "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "100", 5, null, NOW, "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "100", 5, null, NOW.plusSeconds(366L * 86400 + 1), "x").isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "100", 5, null, NOW.plusSeconds(366L * 86400), "x").isEmpty());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "100", 5, null, ok, " ").isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "100", 5, null, ok, "x".repeat(201)).isPresent());
        assertTrue(validate(7L, List.of(1L), "AUD", "10", "100", 5, null, ok, "x".repeat(200)).isEmpty());
    }
}
