package com.banking.transactionsservice.mandates;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * The signed part of a mandate: everything a customer agreed to and an attacker with database write access would
 * want to widen. Counters and status are deliberately not part of it.
 */
public record MandateTerms(UUID id, long userId, long fromAccountId, List<Long> payeeAccountIds, String currency,
                           BigDecimal maxAmountPerPayment, BigDecimal maxTotalAmount, int maxUses,
                           BigDecimal stepUpThreshold, Instant validUntil) {

    /** {@code v1|{id}|{userId}|{from}|{sorted payees}|{currency}|{perPayment}|{total}|{maxUses}|{stepUp or -}|{epoch seconds}}. */
    public String canonical() {
        Long[] payees = payeeAccountIds.toArray(Long[]::new);
        Arrays.sort(payees);
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < payees.length; i++) {
            if (i > 0) joined.append(',');
            joined.append(payees[i]);
        }
        return "v1|" + id + "|" + userId + "|" + fromAccountId + "|" + joined + "|" + currency.trim()
                + "|" + scale4(maxAmountPerPayment) + "|" + scale4(maxTotalAmount) + "|" + maxUses
                + "|" + (stepUpThreshold == null ? "-" : scale4(stepUpThreshold))
                + "|" + validUntil.getEpochSecond();
    }

    static String scale4(BigDecimal value) {
        return value.setScale(4, RoundingMode.UNNECESSARY).toPlainString();
    }
}
