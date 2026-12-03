package com.banking.accountsservice.ledger;

import java.util.Currency;

/** Currency minor-unit scale for amounts the ledger computes itself (interest, fees). */
public final class LedgerCurrency {
    private LedgerCurrency() {}

    /**
     * Minor-unit digits from {@link Currency#getDefaultFractionDigits()}, limited to the 0 to 2 decimals the
     * NUMERIC(19,2) ledger columns hold. Pseudo-currencies (no fraction digits defined) use 2.
     */
    public static int scale(String currency) {
        int digits;
        try {
            digits = Currency.getInstance(currency).getDefaultFractionDigits();
        } catch (IllegalArgumentException unknown) {
            return 2;
        }
        return digits < 0 ? 2 : Math.min(digits, 2);
    }
}
