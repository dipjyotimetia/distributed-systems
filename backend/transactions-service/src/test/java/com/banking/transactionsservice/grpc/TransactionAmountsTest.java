package com.banking.transactionsservice.grpc;

import com.banking.transactionsservice.entity.Transaction;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TransactionAmountsTest {
    private static Transaction transfer(String amount, String sourceCurrency) {
        var transaction = new Transaction(7L, 1L, 2L, amount == null ? null : new BigDecimal(amount),
                Transaction.TransactionType.TRANSFER, "test");
        transaction.setSourceCurrency(sourceCurrency);
        return transaction;
    }

    @Test
    void usesTheCurrencyMinorUnitExponent() {
        assertEquals(new TransactionAmounts.Amount(1234, "AUD"), TransactionAmounts.of(transfer("12.34", "AUD"), "AUD"));
        assertEquals(new TransactionAmounts.Amount(500, "JPY"), TransactionAmounts.of(transfer("500", "JPY"), "AUD"));
        assertEquals(new TransactionAmounts.Amount(1500, "KWD"), TransactionAmounts.of(transfer("1.500", "KWD"), "AUD"));
    }

    @Test
    void isExactForValuesADoubleCannotHold() {
        // 0.1 + 0.2 style values and very large amounts must not drift.
        assertEquals(new TransactionAmounts.Amount(30, "AUD"), TransactionAmounts.of(transfer("0.30", "AUD"), "AUD"));
        assertEquals(new TransactionAmounts.Amount(9_007_199_254_740_993L, "AUD"),
                TransactionAmounts.of(transfer("90071992547409.93", "AUD"), "AUD"));
    }

    @Test
    void fallsBackToTheConfiguredCurrencyWhenNoSourceCurrencyIsRecorded() {
        assertEquals(new TransactionAmounts.Amount(250, "AUD"), TransactionAmounts.of(transfer("2.50", null), "AUD"));
    }

    @Test
    void saysNothingRatherThanRounding() {
        assertEquals(TransactionAmounts.Amount.UNKNOWN, TransactionAmounts.of(transfer("1.005", "AUD"), "AUD"));
        assertEquals(TransactionAmounts.Amount.UNKNOWN, TransactionAmounts.of(transfer("1.50", "JPY"), "AUD"));
        assertEquals(TransactionAmounts.Amount.UNKNOWN, TransactionAmounts.of(transfer("1.00", "ZZZ"), "AUD"));
        assertEquals(TransactionAmounts.Amount.UNKNOWN, TransactionAmounts.of(transfer("0", "AUD"), "AUD"));
        assertEquals(TransactionAmounts.Amount.UNKNOWN, TransactionAmounts.of(transfer(null, "AUD"), "AUD"));
        assertEquals(TransactionAmounts.Amount.UNKNOWN, TransactionAmounts.of(transfer("1.00", null), null));
        assertEquals(TransactionAmounts.Amount.UNKNOWN,
                TransactionAmounts.of(transfer("99999999999999999.99", "AUD"), "AUD"));
    }
}
