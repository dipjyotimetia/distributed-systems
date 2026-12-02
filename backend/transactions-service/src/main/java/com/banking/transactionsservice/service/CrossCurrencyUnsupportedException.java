package com.banking.transactionsservice.service;

import org.springframework.http.HttpStatus;

/**
 * The ledger moves one amount in one currency between two accounts, so it cannot settle a
 * cross-currency transfer with distinct source and target legs.
 */
public class CrossCurrencyUnsupportedException extends CodedProblemException {
    public static final String CODE = "CROSS_CURRENCY_UNSUPPORTED";

    public CrossCurrencyUnsupportedException() {
        super(HttpStatus.UNPROCESSABLE_ENTITY, CODE,
                "The ledger cannot yet settle transfers between accounts in different currencies");
    }
}
