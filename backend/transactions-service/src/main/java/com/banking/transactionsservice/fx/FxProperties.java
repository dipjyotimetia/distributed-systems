package com.banking.transactionsservice.fx;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

/**
 * FX configuration. {@code rates} maps base currency to quote currency to the mid rate
 * (units of quote currency per one unit of base). Inverse pairs are derived when absent.
 *
 * <p>{@code heldRateMaxAge} bounds how long a held FX transfer's locked rate is honoured: a hold consumes its
 * quote when it is recorded, so without a bound it would be a free option on the rate. A release later than this
 * after the hold fails with FX_HELD_RATE_EXPIRED and the hold is cancelled.
 */
@ConfigurationProperties("transactions.fx")
public record FxProperties(
        @DefaultValue("30s") Duration quoteTtl,
        @DefaultValue("50") BigDecimal spreadBps,
        Map<String, Map<String, BigDecimal>> rates,
        @DefaultValue("24h") Duration heldRateMaxAge) {

    public static final Duration DEFAULT_HELD_RATE_MAX_AGE = Duration.ofHours(24);

    @ConstructorBinding
    public FxProperties {
        rates = rates == null ? Map.of() : Map.copyOf(rates);
        heldRateMaxAge = heldRateMaxAge == null ? DEFAULT_HELD_RATE_MAX_AGE : heldRateMaxAge;
    }

    public FxProperties(Duration quoteTtl, BigDecimal spreadBps, Map<String, Map<String, BigDecimal>> rates) {
        this(quoteTtl, spreadBps, rates, DEFAULT_HELD_RATE_MAX_AGE);
    }
}
