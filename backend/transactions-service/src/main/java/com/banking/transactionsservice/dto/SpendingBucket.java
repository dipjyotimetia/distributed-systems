package com.banking.transactionsservice.dto;

public record SpendingBucket(String category, String currency, long count, String total) {
}
