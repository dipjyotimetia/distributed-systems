package com.banking.transactionsservice.limits;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class LimitPolicyTest {
    private static final EffectiveLimits LIMITS = new EffectiveLimits("standard", new BigDecimal("1000.00"),
            new BigDecimal("600.00"), 3, Duration.ofMinutes(10), new BigDecimal("500.00"));

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    @Test
    void allowsAmountsInsideEveryLimit() {
        assertTrue(LimitPolicy.evaluate(LIMITS, d("100"), d("0"), 0).isEmpty());
    }

    @Test
    void perTransactionMaxIsInclusive() {
        assertTrue(LimitPolicy.evaluate(LIMITS, d("600.00"), d("0"), 0).isEmpty());
        var violation = LimitPolicy.evaluate(LIMITS, d("600.01"), d("0"), 0).orElseThrow();
        assertEquals(LimitType.PER_TRANSACTION, violation.type());
        assertEquals(d("600.00"), violation.limit());
    }

    @Test
    void dailyLimitCountsAlreadyUsedAmountAndIsInclusive() {
        assertTrue(LimitPolicy.evaluate(LIMITS, d("400.00"), d("600.00"), 0).isEmpty());
        var violation = LimitPolicy.evaluate(LIMITS, d("400.01"), d("600.00"), 0).orElseThrow();
        assertEquals(LimitType.DAILY, violation.type());
        assertEquals(d("600.00"), violation.used());
        assertEquals(d("400.01"), violation.requested());
    }

    @Test
    void velocityRejectsOnceTheWindowIsFull() {
        assertTrue(LimitPolicy.evaluate(LIMITS, d("1"), d("0"), 2).isEmpty());
        var violation = LimitPolicy.evaluate(LIMITS, d("1"), d("0"), 3).orElseThrow();
        assertEquals(LimitType.VELOCITY, violation.type());
        assertEquals(d("3"), violation.limit());
    }

    @Test
    void reportsPerTransactionBeforeDailyBeforeVelocity() {
        assertEquals(LimitType.PER_TRANSACTION, LimitPolicy.evaluate(LIMITS, d("700"), d("900"), 9).orElseThrow().type());
        assertEquals(LimitType.DAILY, LimitPolicy.evaluate(LIMITS, d("200"), d("900"), 9).orElseThrow().type());
    }

    @Test
    void nullLimitsAreUnlimited() {
        var unlimited = new EffectiveLimits("none", null, null, null, null, null);
        assertTrue(LimitPolicy.evaluate(unlimited, d("999999999"), d("999999999"), 1_000_000).isEmpty());
        assertFalse(LimitPolicy.requiresHold(unlimited, d("999999999")));
    }

    @Test
    void holdThresholdIsInclusive() {
        assertFalse(LimitPolicy.requiresHold(LIMITS, d("499.99")));
        assertTrue(LimitPolicy.requiresHold(LIMITS, d("500.00")));
    }

    @Test
    void exceptionCarriesStableCodeAndLimitName() {
        var violation = LimitPolicy.evaluate(LIMITS, d("200"), d("900"), 0).orElseThrow();
        var failure = new LimitExceededException(violation, "AUD");
        assertEquals(422, failure.getStatusCode().value());
        assertEquals("LIMIT_EXCEEDED", failure.code());
        assertEquals("LIMIT_EXCEEDED", failure.getBody().getProperties().get("code"));
        assertEquals("DAILY", failure.getBody().getProperties().get("limit"));
        assertEquals("1000.00", failure.getBody().getProperties().get("limitValue"));
        assertEquals("LIMIT_EXCEEDED_DAILY", failure.reasonCode());
        assertEquals("LIMIT_CURRENCY_UNSUPPORTED", LimitExceededException.currencyUnsupported("XXX").reasonCode());
    }
}
