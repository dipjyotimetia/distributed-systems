package com.banking.transactionsservice.dto;

import java.time.LocalDate;
import java.util.List;

/**
 * Completed movements in {@code [start, end)}. Withdrawals are spending, deposits are income, and transfers
 * between the caller's own accounts are internal. Pending, held, failed and cancelled rows are excluded.
 */
public record SpendingBreakdown(
        LocalDate start,
        LocalDate end,
        List<SpendingBucket> spending,
        List<SpendingBucket> income,
        List<SpendingBucket> internalTransfers) {
}
