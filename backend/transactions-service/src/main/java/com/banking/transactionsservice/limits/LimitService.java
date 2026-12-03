package com.banking.transactionsservice.limits;

import com.banking.transactionsservice.fx.CurrencyMath;
import com.banking.transactionsservice.fx.FxRateProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * Enforces outbound limits. {@link #authorize} and {@link #record} must run inside the database
 * transaction that performs the movement: {@code authorize} takes a per-customer row lock that is
 * held until that transaction ends, so two concurrent movements cannot both pass the same limit,
 * and {@code record} writes the usage row that the next movement will see.
 */
@Service
public class LimitService {
    private static final Logger logger = LoggerFactory.getLogger(LimitService.class);
    private static final Duration RETENTION = Duration.ofDays(7);

    private final JdbcTemplate jdbc;
    private final LimitsProperties properties;
    private final FxRateProvider rates;
    private final Clock clock;

    public LimitService(JdbcTemplate jdbc, LimitsProperties properties, FxRateProvider rates, Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.rates = rates;
        this.clock = clock;
    }

    public boolean enabled() {
        return properties.enabled();
    }

    public String limitCurrency() {
        return properties.currency();
    }

    /** Tier limits from config with the customer's non-null override columns applied. */
    public EffectiveLimits limitsFor(long userId) {
        List<EffectiveLimits> overrides = jdbc.query("""
                SELECT tier, daily_limit, per_transaction_max, velocity_count, velocity_window_seconds, hold_threshold
                FROM transactions_service.customer_limit_overrides WHERE user_id = ?
                """, (row, index) -> {
            // An unknown or absent tier name falls back to the default tier.
            String named = row.getString("tier");
            String effectiveTier = tier(named) != null ? named : properties.defaultTier();
            LimitsProperties.Tier base = tier(effectiveTier);
            if (base == null) base = new LimitsProperties.Tier(null, null, null, null, null);
            BigDecimal daily = row.getBigDecimal("daily_limit");
            BigDecimal perTx = row.getBigDecimal("per_transaction_max");
            Integer count = row.getObject("velocity_count", Integer.class);
            Integer window = row.getObject("velocity_window_seconds", Integer.class);
            BigDecimal hold = row.getBigDecimal("hold_threshold");
            return new EffectiveLimits(effectiveTier,
                    daily != null ? daily : base.dailyLimit(),
                    perTx != null ? perTx : base.perTransactionMax(),
                    count != null ? count : base.velocityCount(),
                    window != null ? Duration.ofSeconds(window) : base.velocityWindow(),
                    hold != null ? hold : base.holdThreshold());
        }, userId);
        if (!overrides.isEmpty()) return overrides.getFirst();
        LimitsProperties.Tier tier = tier(properties.defaultTier());
        if (tier == null) {
            logger.warn("No limits configured for tier {}; customer {} is unlimited", properties.defaultTier(), userId);
            tier = new LimitsProperties.Tier(null, null, null, null, null);
        }
        return new EffectiveLimits(properties.defaultTier(), tier.dailyLimit(), tier.perTransactionMax(),
                tier.velocityCount(), tier.velocityWindow(), tier.holdThreshold());
    }

    /** Converts to the limit currency at the mid rate; a null currency means the limit currency. */
    public BigDecimal toBase(BigDecimal amount, String currency) {
        if (currency == null || currency.equals(properties.currency())) return amount;
        BigDecimal rate = rates.midRate(currency, properties.currency())
                .orElseThrow(() -> LimitExceededException.currencyUnsupported(currency));
        return CurrencyMath.convertNearest(amount, rate, properties.currency());
    }

    /** Rejects an amount above the per-transaction maximum without locking or recording anything. */
    public void checkPerTransaction(long userId, BigDecimal amount, String currency) {
        if (!enabled()) return;
        BigDecimal base = toBase(amount, currency);
        EffectiveLimits limits = limitsFor(userId);
        LimitPolicy.evaluate(new EffectiveLimits(limits.tier(), null, limits.perTransactionMax(), null, null, null),
                        base, BigDecimal.ZERO, 0)
                .ifPresent(violation -> {
                    throw new LimitExceededException(violation, properties.currency());
                });
    }

    public boolean requiresHold(long userId, BigDecimal amount, String currency) {
        return enabled() && LimitPolicy.requiresHold(limitsFor(userId), toBase(amount, currency));
    }

    /**
     * Locks the customer's limit row and evaluates all limits against recorded usage.
     *
     * @throws LimitExceededException when the movement would breach a limit
     */
    public void authorize(long userId, BigDecimal amount, String currency) {
        if (!enabled()) return;
        requireTransaction();
        BigDecimal base = toBase(amount, currency);
        lock(userId);
        EffectiveLimits limits = limitsFor(userId);
        Instant now = clock.instant();
        BigDecimal usedToday = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount_base), 0) FROM transactions_service.limit_events
                WHERE user_id = ? AND occurred_at >= ?
                """, BigDecimal.class, userId, utc(dayStart(now)));
        long recent = 0;
        if (limits.velocityCount() != null && limits.velocityWindow() != null) {
            Long count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM transactions_service.limit_events
                    WHERE user_id = ? AND occurred_at > ?
                    """, Long.class, userId, utc(now.minus(limits.velocityWindow())));
            recent = count == null ? 0 : count;
        }
        Optional<LimitPolicy.Violation> violation = LimitPolicy.evaluate(
                velocityAware(limits), base, usedToday == null ? BigDecimal.ZERO : usedToday, recent);
        violation.ifPresent(found -> {
            throw new LimitExceededException(found, properties.currency());
        });
    }

    /**
     * Records the movement against the customer's usage. Idempotent per {@code reference}, so a
     * retried movement is counted once. Call after the ledger accepted the movement, in the same
     * transaction as {@link #authorize}.
     */
    public void record(long userId, BigDecimal amount, String currency, String reference) {
        if (!enabled()) return;
        requireTransaction();
        BigDecimal base = toBase(amount, currency);
        String code = currency == null ? properties.currency() : currency;
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO transactions_service.limit_events (user_id, reference, currency, amount, amount_base, occurred_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """, userId, reference, code, amount, base, utc(now));
        // Keep at least a week, and never less than this customer's velocity window.
        Duration window = limitsFor(userId).velocityWindow();
        Duration retention = window != null && window.compareTo(RETENTION) > 0 ? window : RETENTION;
        jdbc.update("DELETE FROM transactions_service.limit_events WHERE user_id = ? AND occurred_at < ?",
                userId, utc(now.minus(retention)));
    }

    /**
     * Takes the customer's limit row. On PostgreSQL the wait is bounded by a transaction-local
     * lock_timeout, and the statements run under a savepoint so a timeout does not abort the caller's
     * transaction (the movements worker keeps using it to defer the retry).
     */
    private void lock(long userId) {
        try {
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                if ("PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
                    try (var set = connection.prepareStatement("SELECT set_config('lock_timeout', ?, true)")) {
                        set.setString(1, properties.lockTimeout().toMillis() + "ms");
                        set.execute();
                    }
                }
                Savepoint savepoint = connection.setSavepoint();
                try {
                    try (var insert = connection.prepareStatement(
                            "INSERT INTO transactions_service.customer_limit_locks (user_id) VALUES (?) ON CONFLICT DO NOTHING")) {
                        insert.setLong(1, userId);
                        insert.executeUpdate();
                    }
                    try (var select = connection.prepareStatement(
                            "SELECT user_id FROM transactions_service.customer_limit_locks WHERE user_id = ? FOR UPDATE")) {
                        select.setLong(1, userId);
                        select.executeQuery().close();
                    }
                    connection.releaseSavepoint(savepoint);
                } catch (SQLException failure) {
                    connection.rollback(savepoint);
                    throw failure;
                }
                return null;
            });
        } catch (PessimisticLockingFailureException | QueryTimeoutException busy) {
            throw new LimitBusyException(busy);
        }
    }

    /** True when a movement with this reference has already been charged against the customer's limits. */
    public boolean isCharged(String reference) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM transactions_service.limit_events WHERE reference = ?", Integer.class, reference);
        return count != null && count > 0;
    }

    /** Authorizes and records in one step, once per reference: later calls for a charged reference do nothing. */
    public void charge(long userId, BigDecimal amount, String currency, String reference) {
        if (!enabled() || isCharged(reference)) return;
        authorize(userId, amount, currency);
        record(userId, amount, currency, reference);
    }

    /** Removes a movement's charge after the ledger definitively refused it. */
    public void release(String reference) {
        jdbc.update("DELETE FROM transactions_service.limit_events WHERE reference = ?", reference);
    }

    private LimitsProperties.Tier tier(String name) {
        return name == null ? null : properties.tiers().get(name);
    }

    private static EffectiveLimits velocityAware(EffectiveLimits limits) {
        // Without a window the velocity count cannot be evaluated; treat it as unlimited.
        return limits.velocityWindow() == null
                ? new EffectiveLimits(limits.tier(), limits.dailyLimit(), limits.perTransactionMax(), null, null, limits.holdThreshold())
                : limits;
    }

    private Instant dayStart(Instant now) {
        ZoneId zone = ZoneId.of(properties.zone());
        return now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Limit checks must run in the movement's database transaction");
        }
    }
}
