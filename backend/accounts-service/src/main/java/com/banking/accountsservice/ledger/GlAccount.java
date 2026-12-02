package com.banking.accountsservice.ledger;

/** Chart of accounts. Codes mirror accounts_service.gl_accounts seeded by V7. */
public enum GlAccount {
    CLEARING_NOSTRO(Type.ASSET),
    CUSTOMER_DEPOSITS(Type.LIABILITY),
    SUSPENSE(Type.LIABILITY),
    OPENING_BALANCE_EQUITY(Type.EQUITY),
    FEE_INCOME(Type.INCOME),
    INTEREST_EXPENSE(Type.EXPENSE);

    public enum Type { ASSET, LIABILITY, EQUITY, INCOME, EXPENSE }

    private final Type type;

    GlAccount(Type type) {
        this.type = type;
    }

    public Type type() {
        return type;
    }

    public String code() {
        return name();
    }
}
