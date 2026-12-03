package com.banking.transactionsservice.limits;

import java.math.BigDecimal;
import java.util.Optional;

/** Pure limit evaluation. Persistence and locking live in {@link LimitService}. */
public final class LimitPolicy {
    private LimitPolicy() {}

    public record Violation(LimitType type, BigDecimal limit, BigDecimal used, BigDecimal requested) {}

    /**
     * @param amount      requested outbound amount, in the limit currency
     * @param usedToday   outbound total already recorded for the current day
     * @param recentCount outbound movements already recorded inside the velocity window
     */
    public static Optional<Violation> evaluate(EffectiveLimits limits, BigDecimal amount,
                                               BigDecimal usedToday, long recentCount) {
        if (limits.perTransactionMax() != null && amount.compareTo(limits.perTransactionMax()) > 0) {
            return Optional.of(new Violation(LimitType.PER_TRANSACTION, limits.perTransactionMax(), BigDecimal.ZERO, amount));
        }
        if (limits.dailyLimit() != null && usedToday.add(amount).compareTo(limits.dailyLimit()) > 0) {
            return Optional.of(new Violation(LimitType.DAILY, limits.dailyLimit(), usedToday, amount));
        }
        if (limits.velocityCount() != null && recentCount >= limits.velocityCount()) {
            return Optional.of(new Violation(LimitType.VELOCITY, BigDecimal.valueOf(limits.velocityCount()),
                    BigDecimal.valueOf(recentCount), amount));
        }
        return Optional.empty();
    }

    public static boolean requiresHold(EffectiveLimits limits, BigDecimal amount) {
        return limits.holdThreshold() != null && amount.compareTo(limits.holdThreshold()) >= 0;
    }
}
