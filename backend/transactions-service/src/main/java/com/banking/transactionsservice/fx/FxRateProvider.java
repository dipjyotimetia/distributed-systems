package com.banking.transactionsservice.fx;

import java.math.BigDecimal;
import java.util.Optional;

/** Source of mid-market FX rates. Implementations must be deterministic for a given input. */
public interface FxRateProvider {
    /** Units of {@code quote} per one unit of {@code base}, or empty when the pair is not supported. */
    Optional<BigDecimal> midRate(String base, String quote);
}
