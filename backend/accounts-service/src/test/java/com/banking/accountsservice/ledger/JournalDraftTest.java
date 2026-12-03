package com.banking.accountsservice.ledger;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class JournalDraftTest {
    private static final LocalDate DAY = LocalDate.of(2026, 1, 30);

    private static JournalDraft draft(JournalLine... lines) {
        return new JournalDraft(UUID.randomUUID(), "TEST", null, DAY, List.of(lines));
    }

    @Test
    void acceptsABalancedTransfer() {
        var entry = draft(
                JournalLine.customer(1, Side.DEBIT, "USD", new BigDecimal("10.00")),
                JournalLine.customer(2, Side.CREDIT, "USD", new BigDecimal("10.00")));
        assertEquals(2, entry.lines().size());
    }

    @Test
    void acceptsSplitLegsThatSumToTheSameTotal() {
        draft(JournalLine.customer(1, Side.DEBIT, "USD", new BigDecimal("10.00")),
                JournalLine.gl(GlAccount.FEE_INCOME, Side.CREDIT, "USD", new BigDecimal("0.25")),
                JournalLine.customer(2, Side.CREDIT, "USD", new BigDecimal("9.75")));
    }

    @Test
    void rejectsUnbalancedEntries() {
        var error = assertThrows(JournalImbalanceException.class, () -> draft(
                JournalLine.customer(1, Side.DEBIT, "USD", new BigDecimal("10.00")),
                JournalLine.customer(2, Side.CREDIT, "USD", new BigDecimal("9.99"))));
        assertTrue(error.getMessage().contains("USD"));
    }

    @Test
    void balancesPerCurrencyNotInAggregate() {
        // 10 USD debit against a 10 EUR credit nets to zero numerically but is not balanced per currency.
        assertThrows(JournalImbalanceException.class, () -> draft(
                JournalLine.customer(1, Side.DEBIT, "USD", new BigDecimal("10.00")),
                JournalLine.gl(GlAccount.CLEARING_NOSTRO, Side.CREDIT, "EUR", new BigDecimal("10.00"))));
        // Two independently balanced currencies in one entry are fine.
        draft(JournalLine.customer(1, Side.DEBIT, "USD", new BigDecimal("10.00")),
                JournalLine.gl(GlAccount.CLEARING_NOSTRO, Side.CREDIT, "USD", new BigDecimal("10.00")),
                JournalLine.gl(GlAccount.CLEARING_NOSTRO, Side.DEBIT, "EUR", new BigDecimal("5.00")),
                JournalLine.customer(2, Side.CREDIT, "EUR", new BigDecimal("5.00")));
    }

    @Test
    void rejectsSingleLineEntries() {
        assertThrows(JournalImbalanceException.class,
                () -> draft(JournalLine.customer(1, Side.DEBIT, "USD", new BigDecimal("10.00"))));
    }

    @Test
    void linesValidateTheirOwnShape() {
        assertThrows(IllegalArgumentException.class,
                () -> JournalLine.gl(GlAccount.FEE_INCOME, Side.CREDIT, "USD", BigDecimal.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> JournalLine.gl(GlAccount.FEE_INCOME, Side.CREDIT, "USD", new BigDecimal("-1.00")));
        assertThrows(IllegalArgumentException.class,
                () -> JournalLine.gl(GlAccount.FEE_INCOME, Side.CREDIT, "usd", BigDecimal.ONE));
        assertThrows(ArithmeticException.class,
                () -> JournalLine.gl(GlAccount.FEE_INCOME, Side.CREDIT, "USD", new BigDecimal("1.005")));
        assertThrows(IllegalArgumentException.class,
                () -> new JournalLine(GlAccount.CUSTOMER_DEPOSITS, null, Side.CREDIT, "USD", BigDecimal.ONE));
        assertThrows(IllegalArgumentException.class,
                () -> new JournalLine(GlAccount.FEE_INCOME, 5L, Side.CREDIT, "USD", BigDecimal.ONE));
    }

    @Test
    void chartOfAccountsCoversEveryAccountType() {
        var types = java.util.Arrays.stream(GlAccount.values()).map(GlAccount::type).distinct().toList();
        assertTrue(types.containsAll(List.of(GlAccount.Type.values())));
        assertEquals(GlAccount.Type.LIABILITY, GlAccount.CUSTOMER_DEPOSITS.type());
    }
}
