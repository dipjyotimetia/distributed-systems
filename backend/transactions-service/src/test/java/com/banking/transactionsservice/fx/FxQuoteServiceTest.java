package com.banking.transactionsservice.fx;

import com.banking.transactionsservice.config.LimitsTestSupport;
import com.banking.transactionsservice.config.LimitsTestSupport.MutableClock;
import com.banking.transactionsservice.service.CodedProblemException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FxQuoteServiceTest {
    private JdbcTemplate jdbc;
    private MutableClock clock;
    private FxQuoteService quotes;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(LimitsTestSupport.database());
        clock = new MutableClock(Instant.parse("2026-03-10T10:00:00Z"));
        var properties = new FxProperties(Duration.ofSeconds(30), new BigDecimal("50"),
                Map.of("AUD", Map.of("USD", new BigDecimal("0.65"), "JPY", new BigDecimal("98.5"))));
        quotes = new FxQuoteService(jdbc, new ConfiguredFxRateProvider(properties), properties, clock);
    }

    private static String code(RuntimeException failure) {
        return ((CodedProblemException) failure).code();
    }

    @Test
    void quoteAppliesTheSpreadToTheMidRateAndExpiresInThirtySeconds() {
        RateLock lock = quotes.quote(1L, "AUD", "USD");
        assertEquals(new BigDecimal("0.65000000"), lock.midRate());
        assertEquals(new BigDecimal("0.64675000"), lock.rate()); // 0.65 less 50 bps
        assertEquals(new BigDecimal("50"), lock.spreadBps());
        assertEquals(Duration.ofSeconds(30), Duration.between(lock.createdAt(), lock.expiresAt()));
        // 100.00 AUD * 0.64675 = 64.675 -> tie -> even neighbour 64.68
        assertEquals(new BigDecimal("64.68"), lock.convert(new BigDecimal("100.00")));
    }

    @Test
    void convertsIntoAZeroDecimalCurrency() {
        RateLock lock = quotes.quote(1L, "AUD", "JPY");
        assertEquals(new BigDecimal("98.00750000"), lock.rate());
        assertEquals(new BigDecimal("9801"), lock.convert(new BigDecimal("100.00")));
    }

    @Test
    void quoteIsReadableOnlyByItsOwner() {
        RateLock lock = quotes.quote(1L, "AUD", "USD");
        assertEquals(lock.id(), quotes.validate(lock.id(), 1L).id());
        assertEquals("FX_QUOTE_NOT_FOUND", code(assertThrows(CodedProblemException.class, () -> quotes.validate(lock.id(), 2L))));
        assertEquals("FX_QUOTE_NOT_FOUND", code(assertThrows(CodedProblemException.class,
                () -> quotes.validate(UUID.randomUUID(), 1L))));
    }

    @Test
    void validAtTheLastMomentExpiredAtTheDeadline() {
        RateLock lock = quotes.quote(1L, "AUD", "USD");
        clock.advance(Duration.ofSeconds(29).plusMillis(999));
        quotes.validate(lock.id(), 1L);
        clock.advance(Duration.ofMillis(1)); // exactly expires_at
        var expired = assertThrows(CodedProblemException.class, () -> quotes.validate(lock.id(), 1L));
        assertEquals("FX_QUOTE_EXPIRED", expired.code());
        assertEquals(422, expired.getStatusCode().value());
    }

    @Test
    void consumingAnExpiredQuoteFailsAndLeavesItUnused() {
        RateLock lock = quotes.quote(1L, "AUD", "USD");
        clock.advance(Duration.ofSeconds(31));
        assertEquals("FX_QUOTE_EXPIRED", code(assertThrows(CodedProblemException.class, () -> quotes.consume(lock.id(), 1L))));
        assertNull(jdbc.queryForObject("SELECT consumed_at FROM transactions_service.fx_quotes WHERE id = ?",
                java.time.OffsetDateTime.class, lock.id()));
    }

    @Test
    void aQuoteIsSingleUse() {
        RateLock lock = quotes.quote(1L, "AUD", "USD");
        quotes.consume(lock.id(), 1L);
        var again = assertThrows(CodedProblemException.class, () -> quotes.consume(lock.id(), 1L));
        assertEquals("FX_QUOTE_ALREADY_USED", again.code());
        assertEquals(409, again.getStatusCode().value());
        assertEquals("FX_QUOTE_ALREADY_USED", code(assertThrows(CodedProblemException.class, () -> quotes.validate(lock.id(), 1L))));
    }

    @Test
    void anotherCustomerCannotConsumeTheQuote() {
        RateLock lock = quotes.quote(1L, "AUD", "USD");
        assertEquals("FX_QUOTE_NOT_FOUND", code(assertThrows(CodedProblemException.class, () -> quotes.consume(lock.id(), 2L))));
        quotes.consume(lock.id(), 1L);
    }

    @Test
    void ofManyConcurrentConsumersExactlyOneWins() throws Exception {
        RateLock lock = quotes.quote(1L, "AUD", "USD");
        int threads = 12;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var wins = new AtomicInteger();
        var losses = new AtomicInteger();
        var futures = new ArrayList<java.util.concurrent.Future<?>>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    quotes.consume(lock.id(), 1L);
                    wins.incrementAndGet();
                } catch (CodedProblemException used) {
                    assertEquals("FX_QUOTE_ALREADY_USED", used.code());
                    losses.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (var future : futures) future.get();
        pool.shutdown();
        assertEquals(1, wins.get());
        assertEquals(threads - 1, losses.get());
    }

    @Test
    void pruneDeletesOnlyQuotesExpiredBeforeTheCutoffInBatches() {
        for (int i = 0; i < 1200; i++) quotes.quote(1L, "AUD", "USD");
        clock.advance(Duration.ofHours(2));
        RateLock fresh = quotes.quote(1L, "AUD", "USD");
        Instant cutoff = clock.instant().minus(Duration.ofHours(1));
        assertEquals(1200, quotes.prune(cutoff));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM transactions_service.fx_quotes", Integer.class));
        quotes.validate(fresh.id(), 1L);
        assertEquals(0, quotes.prune(cutoff));
    }

    @Test
    void rejectsSameUnknownAndUnpricedCurrencies() {
        assertEquals("FX_SAME_CURRENCY", code(assertThrows(CodedProblemException.class, () -> quotes.quote(1L, "AUD", "AUD"))));
        assertEquals("FX_INVALID_CURRENCY", code(assertThrows(CodedProblemException.class, () -> quotes.quote(1L, "AUD", "ZZZ"))));
        assertEquals("FX_RATE_UNAVAILABLE", code(assertThrows(CodedProblemException.class, () -> quotes.quote(1L, "USD", "JPY"))));
    }
}
