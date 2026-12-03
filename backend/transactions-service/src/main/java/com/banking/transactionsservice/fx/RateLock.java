package com.banking.transactionsservice.fx;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A locked customer rate. {@code rate} is what the customer gets (mid less the spread):
 * target amount = source amount * rate.
 */
public record RateLock(UUID id, long userId, String sourceCurrency, String targetCurrency,
                       BigDecimal midRate, BigDecimal rate, BigDecimal spreadBps,
                       Instant createdAt, Instant expiresAt) {

    public BigDecimal convert(BigDecimal sourceAmount) {
        return CurrencyMath.convert(sourceAmount, rate, targetCurrency);
    }
}
