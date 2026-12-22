package com.banking.accountsservice.statements.document;

import com.banking.accountsservice.service.StatementExportService.Period;
import com.banking.accountsservice.service.StatementExportService.PeriodDocument;
import com.banking.accountsservice.service.StatementExportService.PostedEntry;
import com.banking.accountsservice.statements.document.StatementPdf.AccountDetails;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StatementPdfTest {
    // November 2026 in Sydney, which is on daylight time.
    private static final Period NOVEMBER = new Period(
            OffsetDateTime.parse("2026-10-31T13:00:00Z"), OffsetDateTime.parse("2026-11-30T13:00:00Z"));

    private static PostedEntry entry(String amount, String at, String source, String description) {
        return new PostedEntry(1, UUID.randomUUID(), amount, OffsetDateTime.parse(at), source, description);
    }

    private static PeriodDocument statement(List<PostedEntry> entries, String opening, String closing) {
        return new PeriodDocument(2, 7, NOVEMBER, "AUD", opening, entries, closing,
                OffsetDateTime.parse("2026-12-01T00:00:00Z"));
    }

    @Test
    void showsTheAccountTheSydneyDatesAndARunningBalance() throws Exception {
        var entries = List.of(
                entry("-1234.50", "2026-11-05T14:30:00Z", "MOVEMENT", "Payment to Sam Lee: Rent \uD83C\uDFE0"),
                entry("2.25", "2026-11-30T12:00:00Z", "INTEREST", null));
        byte[] pdf = StatementPdf.render(statement(entries, "2000.00", "767.75"), new AccountDetails(
                List.of("Zo\u00eb \u0141ukasz Chan", "1 George St", "Sydney NSW 2000"), "Everyday account", "999001", "123456789"));
        try (var document = Loader.loadPDF(pdf)) {
            assertEquals(1, document.getNumberOfPages());
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            String text = stripper.getText(document);
            for (String expected : List.of("Zo\u00eb \u0141ukasz Chan", "Sydney NSW 2000", "999-001", "123456789",
                    "1 Nov 2026 to 30 Nov 2026", "Payment to Sam Lee: Rent ?", "Interest earned", "1,234.50", "765.50",
                    "Page 1 of 1", "not a statement from a real bank")) {
                assertTrue(text.contains(expected), expected + " is missing from:\n" + text);
            }
            // 2.30 pm UTC on the 5th is already the 6th in Sydney.
            assertTrue(text.contains("6 Nov 2026"), text);
        }
    }

    @Test
    void longStatementsContinueOnNumberedPages() throws Exception {
        var entries = new ArrayList<PostedEntry>();
        for (int i = 0; i < 120; i++) {
            entries.add(entry("1.00", "2026-11-10T00:00:00Z", "MOVEMENT",
                    "A long description that needs more than one line on the page, number " + i));
        }
        byte[] pdf = StatementPdf.render(statement(entries, "0.00", "120.00"),
                new AccountDetails(List.of(), "Savings account", "999001", "123456789"));
        try (var document = Loader.loadPDF(pdf)) {
            int pages = document.getNumberOfPages();
            assertTrue(pages > 3);
            String text = new PDFTextStripper().getText(document);
            assertTrue(text.contains("Page " + pages + " of " + pages));
            assertTrue(text.contains("number 119"));
        }
    }
}
