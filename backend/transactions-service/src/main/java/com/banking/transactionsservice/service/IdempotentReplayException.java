package com.banking.transactionsservice.service;

import com.banking.transactionsservice.entity.Transaction;

/**
 * Thrown when a request lost a race against another request that carried the same Idempotency-Key: the other
 * one already recorded its transaction (and consumed the FX quote). The caller replays that transaction instead
 * of reporting the quote as used.
 */
public class IdempotentReplayException extends RuntimeException {
    private final transient Transaction existing;

    public IdempotentReplayException(Transaction existing) {
        super("Idempotency key already used by transaction " + existing.getId(), null, false, false);
        this.existing = existing;
    }

    public Transaction existing() {
        return existing;
    }
}
