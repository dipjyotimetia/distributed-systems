package com.banking.transactionsservice.limits;

import java.math.BigDecimal;
import java.time.Duration;

/** Limits after applying a customer's override to their tier. Null means unlimited. */
public record EffectiveLimits(String tier, BigDecimal dailyLimit, BigDecimal perTransactionMax,
                              Integer velocityCount, Duration velocityWindow, BigDecimal holdThreshold) {
}
