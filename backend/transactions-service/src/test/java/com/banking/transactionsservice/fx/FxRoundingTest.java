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
    void creditRoundsDownInTheBanksFavour() {
        // Never up, never to nearest: 0.5 -> 0, 1.5 -> 1, 2.5 -> 2, 3.5 -> 3, 2.51 -> 2.
        assertEquals(d("0"), CurrencyMath.convert(d("1"), d("0.5"), "JPY"));
        assertEquals(d("1"), CurrencyMath.convert(d("1"), d("1.5"), "JPY"));
        assertEquals(d("2"), CurrencyMath.convert(d("1"), d("2.5"), "JPY"));
        assertEquals(d("3"), CurrencyMath.convert(d("1"), d("3.5"), "JPY"));
        assertEquals(d("2"), CurrencyMath.convert(d("1"), d("2.51"), "JPY"));
        assertEquals(0, CurrencyMath.convert(d("100.00"), d("98.5"), "JPY").scale());
        assertEquals(d("9850"), CurrencyMath.convert(d("100.00"), d("98.5"), "JPY"));
        // Two-decimal currencies: 0.125 -> 0.12, 0.135 -> 0.13, 64.675 -> 64.67.
        assertEquals(d("0.12"), CurrencyMath.convert(d("1"), d("0.125"), "AUD"));
        assertEquals(d("0.13"), CurrencyMath.convert(d("1"), d("0.135"), "AUD"));
        assertEquals(d("0.13"), CurrencyMath.convert(d("1"), d("0.1351"), "AUD"));
        assertEquals(d("64.67"), CurrencyMath.convert(d("100.00"), d("0.64675"), "USD"));
        assertEquals(d("64.66"), CurrencyMath.convert(d("100.00"), d("0.64665"), "USD"));
    }

    @Test
    void limitAccountingStillRoundsToNearest() {
        assertEquals(d("0.12"), CurrencyMath.convertNearest(d("1"), d("0.125"), "AUD"));
        assertEquals(d("0.14"), CurrencyMath.convertNearest(d("1"), d("0.135"), "AUD"));
    }

    @Test
    void aRoundTripNeverGains() {
        // 1 JPY at 0.0066 USD is 0.0066, which rounds to 0.00 and is refused as too small instead of being
        // turned into 0.01 USD (and then 2 JPY on the way back, as HALF_EVEN did).
        var yenToDollar = d("0.00660000");
        var dollarToYen = d("150.00000000");
        assertEquals(0, CurrencyMath.convert(d("1"), yenToDollar, "USD").signum());
        var tooSmall = assertThrows(com.banking.transactionsservice.service.CodedProblemException.class,
                () -> FxQuoteService.checkAmount(d("1"), "JPY", "USD", yenToDollar));
        assertEquals("FX_AMOUNT_TOO_SMALL", tooSmall.code());
        // Over many amounts the way back never returns more than was sent, whatever the rates.
        for (var rates : new BigDecimal[][] {{d("0.00660000"), d("150.00000000")}, {d("0.00667000"), d("149.50000000")},
                {d("0.00665000"), d("150.00000000")}}) {
            for (int yen = 1; yen <= 20_000; yen++) {
                var start = new BigDecimal(yen);
                var dollars = CurrencyMath.convert(start, rates[0], "USD");
                if (dollars.signum() == 0) continue;
                var back = CurrencyMath.convert(dollars, rates[1], "JPY");
                assertTrue(back.compareTo(start) <= 0, yen + " JPY came back as " + back);
            }
        }
    }

    @Test
    void amountsWithTooManyDecimalsAreRejectedNotRounded() {
        var rate = d("98.00750000");
        var aud = assertThrows(com.banking.transactionsservice.service.CodedProblemException.class,
                () -> FxQuoteService.checkAmount(d("10.005"), "AUD", "JPY", rate));
        assertEquals("FX_AMOUNT_PRECISION", aud.code());
        var jpy = assertThrows(com.banking.transactionsservice.service.CodedProblemException.class,
                () -> FxQuoteService.checkAmount(d("1000.004"), "JPY", "AUD", d("0.01")));
        assertEquals("FX_AMOUNT_PRECISION", jpy.code());
        assertEquals(d("980"), FxQuoteService.checkAmount(d("10.00"), "AUD", "JPY", rate));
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
        assertEquals(d("9800"), lock.convert(d("100.00")));
    }
}
