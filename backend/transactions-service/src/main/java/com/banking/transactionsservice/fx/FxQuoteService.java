package com.banking.transactionsservice.fx;

import com.banking.transactionsservice.service.CodedProblemException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** Issues short-lived, single-use rate locks. */
@Service
public class FxQuoteService {
    /** Problem code for a quote that was already consumed. */
    public static final String ALREADY_USED = "FX_QUOTE_ALREADY_USED";
    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000);
    private static final int PRUNE_BATCH = 500;
    private static final java.time.Duration PRUNE_RETENTION = java.time.Duration.ofDays(1);

    private final JdbcTemplate jdbc;
    private final FxRateProvider rates;
    private final FxProperties properties;
    private final Clock clock;

    private static final RowMapper<RateLock> LOCK = (row, index) -> new RateLock(
            row.getObject("id", UUID.class), row.getLong("user_id"),
            row.getString("source_currency"), row.getString("target_currency"),
            row.getBigDecimal("mid_rate"), row.getBigDecimal("rate"), row.getBigDecimal("spread_bps"),
            row.getObject("created_at", OffsetDateTime.class).toInstant(),
            row.getObject("expires_at", OffsetDateTime.class).toInstant());

    public FxQuoteService(JdbcTemplate jdbc, FxRateProvider rates, FxProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.rates = rates;
        this.properties = properties;
        this.clock = clock;
    }

    public RateLock quote(long userId, String source, String target) {
        return quote(userId, source, target, null);
    }

    /**
     * @param sourceAmount optional amount the customer intends to send. It is checked before a quote is issued:
     *        no more decimals than the source currency allows (nothing is rounded to make it fit), and a
     *        converted amount that is not zero after rounding down.
     */
    public RateLock quote(long userId, String source, String target, BigDecimal sourceAmount) {
        validateCurrency(source);
        validateCurrency(target);
        if (source.equals(target)) {
            throw new CodedProblemException(HttpStatus.BAD_REQUEST, "FX_SAME_CURRENCY",
                    "Source and target currency must differ");
        }
        requireSettleable(source);
        requireSettleable(target);
        BigDecimal mid = rates.midRate(source, target).orElseThrow(() -> new CodedProblemException(
                HttpStatus.UNPROCESSABLE_ENTITY, "FX_RATE_UNAVAILABLE", "No rate for " + source + "/" + target));
        BigDecimal spread = properties.spreadBps();
        BigDecimal rate = mid.multiply(BigDecimal.ONE.subtract(spread.divide(TEN_THOUSAND, 10, RoundingMode.HALF_EVEN)))
                .setScale(ConfiguredFxRateProvider.RATE_SCALE, RoundingMode.HALF_EVEN);
        if (sourceAmount != null) {
            checkAmount(sourceAmount, source, target, rate);
        }
        Instant now = clock.instant();
        var lock = new RateLock(UUID.randomUUID(), userId, source, target, mid, rate, spread,
                now, now.plus(properties.quoteTtl()));
        jdbc.update("""
                INSERT INTO transactions_service.fx_quotes
                    (id, user_id, source_currency, target_currency, mid_rate, rate, spread_bps, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, lock.id(), userId, source, target, mid, rate, spread, utc(lock.createdAt()), utc(lock.expiresAt()));
        return lock;
    }

    /**
     * Read-only check that a quote can still be used by this customer. Authoritative single use is
     * enforced by {@link #consume}, which runs in the movement's database transaction.
     */
    public RateLock validate(UUID quoteId, long userId) {
        RateLock lock = find(quoteId, userId);
        if (isConsumed(quoteId)) {
            throw new CodedProblemException(HttpStatus.CONFLICT, "FX_QUOTE_ALREADY_USED", "Quote was already used");
        }
        if (!clock.instant().isBefore(lock.expiresAt())) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_QUOTE_EXPIRED", "Quote has expired");
        }
        return lock;
    }

    /**
     * Atomically marks the quote used. Call inside the movement's transaction so a failed movement
     * leaves the quote usable. Of two concurrent callers exactly one succeeds.
     */
    public void consume(UUID quoteId, long userId) {
        Instant now = clock.instant();
        int updated = jdbc.update("""
                UPDATE transactions_service.fx_quotes SET consumed_at = ?
                WHERE id = ? AND user_id = ? AND consumed_at IS NULL AND expires_at > ?
                """, utc(now), quoteId, userId, utc(now));
        if (updated == 1) return;
        validate(quoteId, userId);
        // Expiry and use were both fine a moment ago, so a concurrent caller consumed it in between.
        throw new CodedProblemException(HttpStatus.CONFLICT, "FX_QUOTE_ALREADY_USED", "Quote was already used");
    }

    /** Deletes quotes that expired before {@code cutoff}, in batches. Returns how many were removed. */
    public int prune(Instant cutoff) {
        int total = 0;
        int deleted;
        do {
            deleted = jdbc.update("""
                    DELETE FROM transactions_service.fx_quotes WHERE id IN (
                        SELECT id FROM transactions_service.fx_quotes WHERE expires_at < ? LIMIT ?)
                    """, utc(cutoff), PRUNE_BATCH);
            total += deleted;
        } while (deleted == PRUNE_BATCH);
        return total;
    }

    /** Expired quotes are useless; they are kept for a day for support and audit, then dropped. */
    @Scheduled(initialDelay = 60_000, fixedDelayString = "${transactions.fx.prune-delay-ms:600000}")
    public void pruneExpired() {
        prune(clock.instant().minus(PRUNE_RETENTION));
    }

    private RateLock find(UUID quoteId, long userId) {
        return jdbc.query("SELECT * FROM transactions_service.fx_quotes WHERE id = ? AND user_id = ?",
                        LOCK, quoteId, userId).stream().findFirst()
                .orElseThrow(() -> new CodedProblemException(HttpStatus.NOT_FOUND, "FX_QUOTE_NOT_FOUND", "Quote not found"));
    }

    private boolean isConsumed(UUID quoteId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT consumed_at IS NOT NULL FROM transactions_service.fx_quotes WHERE id = ?", Boolean.class, quoteId));
    }

    /**
     * The amount checks shared by quoting and transfers: positive, at most the source currency's decimals as sent,
     * and a credit that is still positive after rounding down to the target currency's minor unit.
     *
     * @return the amount the customer would receive
     */
    public static BigDecimal checkAmount(BigDecimal sourceAmount, String source, String target, BigDecimal rate) {
        if (sourceAmount.signum() <= 0) {
            throw new CodedProblemException(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Amount must be positive");
        }
        if (!CurrencyMath.fitsMinorUnit(sourceAmount, source)) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_AMOUNT_PRECISION",
                    "Amount has more decimals than " + source + " allows");
        }
        BigDecimal credit = CurrencyMath.convert(sourceAmount, rate, target);
        if (credit.signum() == 0) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_AMOUNT_TOO_SMALL",
                    "The amount converts to less than the smallest unit of " + target);
        }
        return credit;
    }

    /** The ledger stores two decimals, so a currency with a three-decimal minor unit (KWD) cannot be settled. */
    private static void requireSettleable(String code) {
        if (CurrencyMath.exponent(code) > 2) {
            throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_CURRENCY_UNSUPPORTED",
                    code + " cannot be settled: the ledger stores at most two decimals");
        }
    }

    private static void validateCurrency(String code) {
        try {
            CurrencyMath.exponent(code);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new CodedProblemException(HttpStatus.BAD_REQUEST, "FX_INVALID_CURRENCY", "Unknown currency: " + code);
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
