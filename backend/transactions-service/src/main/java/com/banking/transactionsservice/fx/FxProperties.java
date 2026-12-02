package com.banking.transactionsservice.fx;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

/**
 * FX configuration. {@code rates} maps base currency to quote currency to the mid rate
 * (units of quote currency per one unit of base). Inverse pairs are derived when absent.
 */
@ConfigurationProperties("transactions.fx")
public record FxProperties(
        @DefaultValue("30s") Duration quoteTtl,
        @DefaultValue("50") BigDecimal spreadBps,
        Map<String, Map<String, BigDecimal>> rates) {

    public FxProperties {
        rates = rates == null ? Map.of() : Map.copyOf(rates);
    }
}
