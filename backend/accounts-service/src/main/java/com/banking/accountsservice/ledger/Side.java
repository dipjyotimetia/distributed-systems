package com.banking.accountsservice.ledger;

public enum Side {
    DEBIT('D'), CREDIT('C');

    private final char code;

    Side(char code) {
        this.code = code;
    }

    public char code() {
        return code;
    }

    public Side opposite() {
        return this == DEBIT ? CREDIT : DEBIT;
    }

    public static Side fromCode(String code) {
        return "D".equals(code) ? DEBIT : CREDIT;
    }
}
