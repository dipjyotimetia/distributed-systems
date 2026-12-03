package com.banking.transactionsservice.mandates;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** A stored mandate: the signed terms plus the mutable usage state. */
public record MandateRow(MandateTerms terms, String purpose, String status, BigDecimal usedAmount, int usedCount,
                         String termsSignature, Instant createdAt, Instant revokedAt) {
    public static final String ACTIVE = "ACTIVE";
    public static final String REVOKED = "REVOKED";
    public static final String EXHAUSTED = "EXHAUSTED";
    public static final String EXPIRED = "EXPIRED";

    public UUID id() {
        return terms.id();
    }

    public long userId() {
        return terms.userId();
    }

    public BigDecimal remainingAmount() {
        return terms.maxTotalAmount().subtract(usedAmount).max(BigDecimal.ZERO);
    }

    /** The status to show: an ACTIVE mandate whose time is up is reported as EXPIRED before anything persists that. */
    public String effectiveStatus(Instant now) {
        return ACTIVE.equals(status) && !now.isBefore(terms.validUntil()) ? EXPIRED : status;
    }
}
