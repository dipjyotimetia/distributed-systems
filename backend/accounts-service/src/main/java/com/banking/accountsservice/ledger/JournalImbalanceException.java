package com.banking.accountsservice.ledger;

public class JournalImbalanceException extends IllegalStateException {
    public JournalImbalanceException(String message) {
        super(message);
    }
}
