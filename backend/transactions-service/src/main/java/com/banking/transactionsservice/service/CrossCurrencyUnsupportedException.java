package com.banking.transactionsservice.service;

import org.springframework.http.HttpStatus;

/**
 * An unquoted transfer between accounts in different currencies. The ledger settles a cross-currency
 * movement only at a rate the customer was quoted, so the customer must request an FX quote first and send its
 * id with the transfer; a quoted transfer never fails with this code.
 */
public class CrossCurrencyUnsupportedException extends CodedProblemException {
    public static final String CODE = "CROSS_CURRENCY_UNSUPPORTED";

    public CrossCurrencyUnsupportedException() {
        super(HttpStatus.UNPROCESSABLE_ENTITY, CODE,
                "Accounts in different currencies need an FX quote: request one and send its quoteId with the transfer");
    }
}
