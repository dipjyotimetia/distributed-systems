package com.banking.transactionsservice.limits;

import com.banking.transactionsservice.config.LimitsTestSupport;
import com.banking.transactionsservice.config.LimitsTestSupport.MutableClock;
import com.banking.transactionsservice.fx.ConfiguredFxRateProvider;
import com.banking.transactionsservice.fx.FxProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LimitServiceTest {
    private static final BigDecimal THOUSAND = new BigDecimal("1000.00");

    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private MutableClock clock;
    private LimitService limits;

    @BeforeEach
    void setUp() {
        dataSource = LimitsTestSupport.database();
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        clock = new MutableClock(Instant.parse("2026-03-10T10:00:00Z"));
        var tiers = Map.of(
                "standard", new LimitsProperties.Tier(new BigDecimal("5000.00"), new BigDecimal("2000.00"), 3,
                        Duration.ofMinutes(10), new BigDecimal("1500.00")),
                "premium", new LimitsProperties.Tier(new BigDecimal("50000.00"), null, null, null, null));
        var properties = new LimitsProperties(true, "AUD", "UTC", "standard", Duration.ofMillis(300), tiers);
        var rates = new ConfiguredFxRateProvider(new FxProperties(Duration.ofSeconds(30), BigDecimal.ZERO,
                Map.of("AUD", Map.of("USD", new BigDecimal("0.5"), "JPY", new BigDecimal("100")))));
        limits = new LimitService(jdbc, properties, rates, clock);
    }

    private void spend(long user, String amount, String reference) {
        tx.executeWithoutResult(status -> {
            limits.authorize(user, new BigDecimal(amount), null);
            limits.record(user, new BigDecimal(amount), null, reference);
        });
    }

    private LimitExceededException rejected(long user, String amount) {
        return assertThrows(LimitExceededException.class, () -> tx.executeWithoutResult(status ->
                limits.authorize(user, new BigDecimal(amount), null)));
    }

    @Test
    void defaultTierAppliesWithoutAnOverride() {
        var effective = limits.limitsFor(7L);
        assertEquals("standard", effective.tier());
        assertEquals(new BigDecimal("5000.00"), effective.dailyLimit());
    }

    @Test
    void overrideReplacesOnlyItsNonNullColumnsAndCanChangeTier() {
        jdbc.update("INSERT INTO transactions_service.customer_limit_overrides (user_id, tier, daily_limit) VALUES (1, 'premium', 750.00)");
        var effective = limits.limitsFor(1L);
        assertEquals("premium", effective.tier());
        assertEquals(new BigDecimal("750.00"), effective.dailyLimit());
        assertNull(effective.perTransactionMax());

        jdbc.update("INSERT INTO transactions_service.customer_limit_overrides (user_id, velocity_count, velocity_window_seconds) VALUES (2, 1, 60)");
        var partial = limits.limitsFor(2L);
        assertEquals("standard", partial.tier());
        assertEquals(new BigDecimal("5000.00"), partial.dailyLimit());
        assertEquals(1, partial.velocityCount());
        assertEquals(Duration.ofSeconds(60), partial.velocityWindow());

        jdbc.update("INSERT INTO transactions_service.customer_limit_overrides (user_id, tier) VALUES (3, 'does-not-exist')");
        assertEquals("standard", limits.limitsFor(3L).tier());
    }

    @Test
    void dailyLimitAccumulatesAcrossMovementsAndResetsNextDay() {
        spend(10, "1900.00", "a");
        clock.advance(Duration.ofMinutes(11)); // outside the velocity window
        spend(10, "1900.00", "b");
        clock.advance(Duration.ofMinutes(11));
        var failure = rejected(10, "1500.00");
        assertEquals(LimitType.DAILY, failure.type());
        spend(10, "1200.00", "c"); // exactly 5000.00 in total is allowed

        clock.advance(Duration.ofHours(14)); // 2026-03-11 UTC
        spend(10, "1900.00", "d");
    }

    @Test
    void perTransactionMaxIsEnforcedBeforeAnythingIsRecorded() {
        assertEquals(LimitType.PER_TRANSACTION, rejected(11, "2000.01").type());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM transactions_service.limit_events", Integer.class));
    }

    @Test
    void velocityCountsOnlyInsideTheRollingWindow() {
        spend(12, "10.00", "v1");
        spend(12, "10.00", "v2");
        spend(12, "10.00", "v3");
        assertEquals(LimitType.VELOCITY, rejected(12, "10.00").type());
        clock.advance(Duration.ofMinutes(9));
        assertEquals(LimitType.VELOCITY, rejected(12, "10.00").type());
        clock.advance(Duration.ofMinutes(2)); // the first three are now 11 minutes old
        spend(12, "10.00", "v4");
    }

    @Test
    void usageIsPerCustomer() {
        spend(20, "2000.00", "x1");
        clock.advance(Duration.ofMinutes(11));
        spend(20, "2000.00", "x2");
        spend(21, "2000.00", "y1");
    }

    @Test
    void recordIsIdempotentPerReference() {
        spend(30, "1000.00", "same");
        tx.executeWithoutResult(status -> limits.record(30, THOUSAND, null, "same"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM transactions_service.limit_events WHERE user_id = 30", Integer.class));
    }

    @Test
    void aRolledBackMovementLeavesNoUsage() {
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            limits.authorize(40, THOUSAND, null);
            limits.record(40, THOUSAND, null, "rolled-back");
            throw new IllegalStateException("ledger failed");
        }));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM transactions_service.limit_events WHERE user_id = 40", Integer.class));
    }

    @Test
    void otherCurrenciesAreConvertedToTheLimitCurrencyAtMid() {
        // 100,000 JPY at 0.01 AUD/JPY is 1,000 AUD; 5,000 USD at 2 AUD/USD is 10,000 AUD.
        assertEquals(new BigDecimal("1000.00"), limits.toBase(new BigDecimal("100000"), "JPY"));
        assertEquals(new BigDecimal("10000.00"), limits.toBase(new BigDecimal("5000.00"), "USD"));
        assertEquals(LimitType.PER_TRANSACTION, assertThrows(LimitExceededException.class,
                () -> limits.checkPerTransaction(50, new BigDecimal("5000.00"), "USD")).type());
        limits.checkPerTransaction(50, new BigDecimal("100000"), "JPY");
        var unsupported = assertThrows(LimitExceededException.class, () -> limits.toBase(THOUSAND, "NZD"));
        assertEquals("LIMIT_CURRENCY_UNSUPPORTED", unsupported.code());
    }

    @Test
    void holdThresholdUsesTheCustomersEffectiveLimits() {
        assertFalse(limits.requiresHold(60, new BigDecimal("1499.99"), null));
        assertTrue(limits.requiresHold(60, new BigDecimal("1500.00"), null));
        jdbc.update("INSERT INTO transactions_service.customer_limit_overrides (user_id, hold_threshold) VALUES (62, 100.00)");
        assertTrue(limits.requiresHold(62, new BigDecimal("100.00"), null));
    }

    @Test
    void authorizeRequiresAnOpenTransaction() {
        assertThrows(IllegalStateException.class, () -> limits.authorize(70, THOUSAND, null));
    }

    @Test
    void disabledLimitsNeverReject() {
        var off = new LimitService(jdbc, new LimitsProperties(false, "AUD", "UTC", "standard", Duration.ofMillis(300), Map.of()),
                new ConfiguredFxRateProvider(new FxProperties(Duration.ofSeconds(30), BigDecimal.ZERO, Map.of())), clock);
        off.authorize(80, new BigDecimal("999999999.00"), null); // no transaction needed either
        assertFalse(off.requiresHold(80, new BigDecimal("999999999.00"), null));
    }

    @Test
    void parallelMovementsCannotBothPassTheDailyLimit() throws Exception {
        // 5,000.00 daily limit, no per-transaction/velocity limits in the way: of 16 parallel
        // 1,000.00 movements exactly five may be accepted.
        jdbc.update("""
                INSERT INTO transactions_service.customer_limit_overrides
                    (user_id, per_transaction_max, velocity_count, velocity_window_seconds)
                VALUES (90, 5000.00, 1000, 600)
                """);
        int threads = 16;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var accepted = new AtomicInteger();
        var rejections = new AtomicInteger();
        var results = new ArrayList<Future<?>>();
        for (int i = 0; i < threads; i++) {
            String reference = "p" + i;
            results.add(pool.submit(() -> {
                start.await();
                try {
                    tx.executeWithoutResult(status -> {
                        limits.authorize(90, THOUSAND, null);
                        // Widen the window between the check and the usage insert.
                        try {
                            Thread.sleep(25);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        limits.record(90, THOUSAND, null, reference);
                    });
                    accepted.incrementAndGet();
                } catch (LimitExceededException daily) {
                    assertEquals(LimitType.DAILY, daily.type());
                    rejections.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (var result : results) result.get();
        pool.shutdown();
        assertEquals(5, accepted.get());
        assertEquals(threads - 5, rejections.get());
        assertEquals(new BigDecimal("5000.00"), jdbc.queryForObject(
                "SELECT SUM(amount_base) FROM transactions_service.limit_events WHERE user_id = 90", BigDecimal.class));
    }

    @Test
    void chargeIsOncePerReferenceAndReleaseGivesItBack() {
        tx.executeWithoutResult(status -> limits.charge(100, THOUSAND, null, "m1"));
        tx.executeWithoutResult(status -> limits.charge(100, THOUSAND, null, "m1")); // a retry
        assertTrue(limits.isCharged("m1"));
        assertEquals(1, usageRows(100));
        limits.release("m1");
        assertFalse(limits.isCharged("m1"));
        assertEquals(0, usageRows(100));
        tx.executeWithoutResult(status -> limits.charge(100, THOUSAND, null, "m1"));
        assertEquals(1, usageRows(100));
    }

    private int usageRows(long user) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM transactions_service.limit_events WHERE user_id = ?", Integer.class, user);
    }

    @Test
    void aLockTimeoutBecomesARetryableBusyErrorAndLeavesTheTransactionUsable() throws Exception {
        var busyDb = LimitsTestSupport.database(300);
        var busyJdbc = new JdbcTemplate(busyDb);
        var busyTx = new TransactionTemplate(new DataSourceTransactionManager(busyDb));
        var busyLimits = new LimitService(busyJdbc, new LimitsProperties(true, "AUD", "UTC", "standard",
                Duration.ofMillis(300), Map.of("standard", new LimitsProperties.Tier(null, null, null, null, null))),
                new ConfiguredFxRateProvider(new FxProperties(Duration.ofSeconds(30), BigDecimal.ZERO, Map.of())), clock);
        var holding = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        Future<?> holder = pool.submit(() -> busyTx.executeWithoutResult(status -> {
            busyLimits.authorize(110, THOUSAND, null);
            holding.countDown();
            try {
                finish.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }));
        holding.await();
        try {
            busyTx.executeWithoutResult(status -> {
                var busy = assertThrows(LimitBusyException.class, () -> busyLimits.authorize(110, THOUSAND, null));
                assertEquals("LIMIT_CHECK_BUSY", busy.code());
                assertEquals(503, busy.getStatusCode().value());
                // The savepoint kept the caller's transaction alive, so it can record a deferral.
                assertEquals(1, busyJdbc.queryForObject("SELECT 1", Integer.class));
            });
        } finally {
            finish.countDown();
            holder.get();
            pool.shutdown();
        }
    }

    @Test
    void dailyWindowStartsAtLocalMidnightNotUtcMidnight() {
        var sydney = sydneyLimits();
        // 2026-03-10T12:59Z is 23:59 in Sydney (UTC+11); two minutes later it is already the next local day.
        clock.advance(Duration.between(clock.instant(), Instant.parse("2026-03-10T12:59:00Z")));
        tx.executeWithoutResult(status -> {
            sydney.authorize(120, new BigDecimal("1000.00"), null);
            sydney.record(120, new BigDecimal("1000.00"), null, "d1");
        });
        clock.advance(Duration.ofMinutes(2));
        var tight = new LimitService(jdbc, new LimitsProperties(true, "AUD", "Australia/Sydney", "standard",
                Duration.ofMillis(300), Map.of("standard", new LimitsProperties.Tier(new BigDecimal("1000.00"), null, null, null, null))),
                new ConfiguredFxRateProvider(new FxProperties(Duration.ofSeconds(30), BigDecimal.ZERO, Map.of())), clock);
        // Same UTC day, new Sydney day: yesterday's 1,000 no longer counts against a 1,000 limit.
        tx.executeWithoutResult(status -> tight.authorize(120, new BigDecimal("1000.00"), null));
    }

    @Test
    void aDaylightSavingEndDayIsTwentyFiveHoursLong() {
        // Sydney DST ends 2026-04-05 03:00 local: Apr 5 starts 2026-04-04T13:00Z and Apr 6 at 2026-04-05T14:00Z.
        var tight = new LimitService(jdbc, new LimitsProperties(true, "AUD", "Australia/Sydney", "standard",
                Duration.ofMillis(300), Map.of("standard", new LimitsProperties.Tier(new BigDecimal("1000.00"), null, null, null, null))),
                new ConfiguredFxRateProvider(new FxProperties(Duration.ofSeconds(30), BigDecimal.ZERO, Map.of())), clock);
        clock.advance(Duration.between(clock.instant(), Instant.parse("2026-04-04T13:30:00Z"))); // Apr 5 00:30 AEDT
        tx.executeWithoutResult(status -> {
            tight.authorize(130, new BigDecimal("1000.00"), null);
            tight.record(130, new BigDecimal("1000.00"), null, "dst1");
        });
        clock.advance(Duration.ofHours(24)); // 2026-04-05T13:30Z = Apr 5 23:30 AEST: still the same, 25-hour, day
        assertEquals(LimitType.DAILY, assertThrows(LimitExceededException.class,
                () -> tx.executeWithoutResult(status -> tight.authorize(130, new BigDecimal("1.00"), null))).type());
        clock.advance(Duration.ofHours(1)); // 14:30Z = Apr 6 00:30 AEST: the next day
        tx.executeWithoutResult(status -> tight.authorize(130, new BigDecimal("1000.00"), null));
    }

    private LimitService sydneyLimits() {
        return new LimitService(jdbc, new LimitsProperties(true, "AUD", "Australia/Sydney", "standard",
                Duration.ofMillis(300), Map.of("standard", new LimitsProperties.Tier(new BigDecimal("5000.00"), null, null, null, null))),
                new ConfiguredFxRateProvider(new FxProperties(Duration.ofSeconds(30), BigDecimal.ZERO, Map.of())), clock);
    }

    @Test
    void usageOlderThanTheRetentionIsPrunedWhenNewUsageIsRecorded() {
        spend(140, "10.00", "old");
        clock.advance(Duration.ofDays(8));
        spend(140, "10.00", "new");
        assertEquals(1, usageRows(140));
        assertTrue(limits.isCharged("new"));
        assertFalse(limits.isCharged("old"));
    }
}
