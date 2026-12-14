package com.banking.transactionsservice.service;

import com.banking.transactionsservice.entity.Transaction.TransactionCategory;
import com.banking.transactionsservice.entity.Transaction.TransactionType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SpendingReportTest {

    @Test
    void groupsByDirectionAndDoesNotSumAcrossCurrencies() {
        var report = SpendingReport.assemble(List.of(
                new SpendingReport.Row(TransactionCategory.GROCERIES, "AUD", TransactionType.WITHDRAWAL, 2, new BigDecimal("10.50")),
                new SpendingReport.Row(TransactionCategory.GROCERIES, "AUD", TransactionType.WITHDRAWAL, 1, new BigDecimal("1.25")),
                new SpendingReport.Row(TransactionCategory.GROCERIES, "USD", TransactionType.WITHDRAWAL, 1, new BigDecimal("4.00")),
                new SpendingReport.Row(TransactionCategory.INCOME, null, TransactionType.DEPOSIT, 1, new BigDecimal("80")),
                new SpendingReport.Row(null, "AUD", TransactionType.TRANSFER, 1, new BigDecimal("15.00")),
                new SpendingReport.Row(TransactionCategory.DINING, "AUD", TransactionType.WITHDRAWAL, 1, new BigDecimal("3.00"))
        ), "AUD", LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-15"));

        assertEquals(LocalDate.parse("2026-12-01"), report.start());
        assertEquals(3, report.spending().size());
        assertEquals("DINING", report.spending().get(0).category());
        assertEquals("GROCERIES", report.spending().get(1).category());
        assertEquals("AUD", report.spending().get(1).currency());
        assertEquals(3, report.spending().get(1).count());
        assertEquals("11.75", report.spending().get(1).total());
        assertEquals("USD", report.spending().get(2).currency());
        assertEquals("80.00", report.income().get(0).total());
        assertEquals("AUD", report.income().get(0).currency());
        assertEquals("TRANSFER", report.internalTransfers().get(0).category());
        assertEquals("15.00", report.internalTransfers().get(0).total());
    }
}
