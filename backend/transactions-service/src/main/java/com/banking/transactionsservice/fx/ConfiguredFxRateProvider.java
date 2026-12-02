package com.banking.transactionsservice.fx;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

/** Static, config-backed rates: no network calls, same answer every time. */
@Component
public class ConfiguredFxRateProvider implements FxRateProvider {
    static final int RATE_SCALE = 8;

    private final FxProperties properties;

    public ConfiguredFxRateProvider(FxProperties properties) {
        this.properties = properties;
    }

    @Override
    public Optional<BigDecimal> midRate(String base, String quote) {
        if (base.equals(quote)) {
            return Optional.of(BigDecimal.ONE.setScale(RATE_SCALE));
        }
        BigDecimal direct = properties.rates().getOrDefault(base, java.util.Map.of()).get(quote);
        if (direct != null && direct.signum() > 0) {
            return Optional.of(direct.setScale(RATE_SCALE, RoundingMode.HALF_EVEN));
        }
        BigDecimal inverse = properties.rates().getOrDefault(quote, java.util.Map.of()).get(base);
        if (inverse != null && inverse.signum() > 0) {
            return Optional.of(BigDecimal.ONE.divide(inverse, RATE_SCALE, RoundingMode.HALF_EVEN));
        }
        return Optional.empty();
    }
}
