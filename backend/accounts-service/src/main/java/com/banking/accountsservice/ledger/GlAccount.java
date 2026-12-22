package com.banking.accountsservice.ledger;

/** Chart of accounts. Codes mirror accounts_service.gl_accounts seeded by V7, V8 (FX positions) and V13 (credit cards). */
public enum GlAccount {
    CLEARING_NOSTRO(Type.ASSET),
    CUSTOMER_DEPOSITS(Type.LIABILITY),
    SUSPENSE(Type.LIABILITY),
    OPENING_BALANCE_EQUITY(Type.EQUITY),
    FEE_INCOME(Type.INCOME),
    INTEREST_EXPENSE(Type.EXPENSE),
    /** Control account of the credit cards: what cardholders owe the bank. */
    CARD_RECEIVABLES(Type.ASSET),
    INTEREST_INCOME(Type.INCOME),
    /** Credited with the source-currency leg of a cross-currency movement (currency taken in from customers). */
    FX_POSITION_BOUGHT(Type.LIABILITY),
    /** Debited with the destination-currency leg of a cross-currency movement (currency paid out to customers). */
    FX_POSITION_SOLD(Type.ASSET);

    public enum Type { ASSET, LIABILITY, EQUITY, INCOME, EXPENSE }

    private final Type type;

    GlAccount(Type type) {
        this.type = type;
    }

    public Type type() {
        return type;
    }

    /** Control accounts carry the customer legs; every other account carries none. */
    public boolean isControl() {
        return this == CUSTOMER_DEPOSITS || this == CARD_RECEIVABLES;
    }

    public String code() {
        return name();
    }
}
