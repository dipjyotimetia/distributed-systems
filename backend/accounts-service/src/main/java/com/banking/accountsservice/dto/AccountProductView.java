package com.banking.accountsservice.dto;

/**
 * Terms the catalogue publishes. Decimal fields are plain strings so a rate is not a binary float.
 */
public record AccountProductView(
        String code,
        String name,
        String summary,
        String annualInterestRate,
        String monthlyFee,
        String interestPosting,
        String feePosting,
        String accrualBasis) {
}
