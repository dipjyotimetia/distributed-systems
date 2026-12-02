package com.banking.transactionsservice.limits;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

/**
 * Tier limits. A null value means "no limit" for that dimension. Amounts are denominated
 * in {@code currency}; movements in other currencies are converted at the mid rate.
 */
@ConfigurationProperties("transactions.limits")
public record LimitsProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("AUD") String currency,
        @DefaultValue("Australia/Sydney") String zone,
        @DefaultValue("standard") String defaultTier,
        @DefaultValue("1500ms") Duration lockTimeout,
        Map<String, Tier> tiers) {

    public LimitsProperties {
        tiers = tiers == null ? Map.of() : Map.copyOf(tiers);
    }

    public record Tier(BigDecimal dailyLimit, BigDecimal perTransactionMax, Integer velocityCount,
                       Duration velocityWindow, BigDecimal holdThreshold) {}
}
