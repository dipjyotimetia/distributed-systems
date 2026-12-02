package com.banking.transactionsservice.fx;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FxRoundingTest {

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    @Test
    void exponentsComeFromIso4217() {
        assertEquals(0, CurrencyMath.exponent("JPY"));
        assertEquals(2, CurrencyMath.exponent("AUD"));
        assertEquals(3, CurrencyMath.exponent("KWD"));
        assertThrows(IllegalArgumentException.class, () -> CurrencyMath.exponent("ZZZ"));
    }

    @Test
    void zeroDecimalCurrencyRoundsToWholeUnitsHalfEven() {
        // Exact ties go to the even neighbour: 0.5 -> 0, 1.5 -> 2, 2.5 -> 2, 3.5 -> 4.
        assertEquals(d("0"), CurrencyMath.convert(d("1"), d("0.5"), "JPY"));
        assertEquals(d("2"), CurrencyMath.convert(d("1"), d("1.5"), "JPY"));
        assertEquals(d("2"), CurrencyMath.convert(d("1"), d("2.5"), "JPY"));
        assertEquals(d("4"), CurrencyMath.convert(d("1"), d("3.5"), "JPY"));
        // Not a tie: rounds to the nearest.
        assertEquals(d("3"), CurrencyMath.convert(d("1"), d("2.51"), "JPY"));
        assertEquals(0, CurrencyMath.convert(d("100.00"), d("98.5"), "JPY").scale());
        assertEquals(d("9850"), CurrencyMath.convert(d("100.00"), d("98.5"), "JPY"));
    }

    @Test
    void twoDecimalCurrencyRoundsHalfEvenNotHalfUp() {
        // 0.125 and 0.135 are exact ties at two decimals: half-even gives 0.12 and 0.14.
        assertEquals(d("0.12"), CurrencyMath.convert(d("1"), d("0.125"), "AUD"));
        assertEquals(d("0.14"), CurrencyMath.convert(d("1"), d("0.135"), "AUD"));
        assertEquals(d("0.14"), CurrencyMath.convert(d("1"), d("0.1351"), "AUD"));
        // 100.00 * 0.64675 = 64.675 is a tie; the even neighbour is 64.68.
        assertEquals(d("64.68"), CurrencyMath.convert(d("100.00"), d("0.64675"), "USD"));
        assertEquals(d("64.66"), CurrencyMath.convert(d("100.00"), d("0.64665"), "USD"));
    }

    @Test
    void threeDecimalCurrencyKeepsThreeDecimals() {
        assertEquals(d("20.000"), CurrencyMath.convert(d("100.00"), d("0.2"), "KWD"));
        assertEquals(d("0.002"), CurrencyMath.convert(d("0.01"), d("0.2"), "KWD"));
    }

    @Test
    void providerDerivesInverseAndIdentityPairs() {
        var provider = new ConfiguredFxRateProvider(new FxProperties(Duration.ofSeconds(30), d("50"),
                Map.of("AUD", Map.of("USD", d("0.65"), "JPY", d("98.5")))));
        assertEquals(d("0.65000000"), provider.midRate("AUD", "USD").orElseThrow());
        assertEquals(d("1.53846154"), provider.midRate("USD", "AUD").orElseThrow());
        assertEquals(d("1.00000000"), provider.midRate("EUR", "EUR").orElseThrow());
        assertTrue(provider.midRate("USD", "JPY").isEmpty());
    }

    @Test
    void rateLockConvertsWithItsCustomerRate() {
        var lock = new RateLock(java.util.UUID.randomUUID(), 1L, "AUD", "JPY", d("98.5"), d("98.00750000"),
                d("50"), java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(30));
        assertEquals(d("9801"), lock.convert(d("100.00")));
    }
}
