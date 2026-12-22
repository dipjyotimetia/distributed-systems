package com.banking.accountsservice.statements.document;

import com.banking.accountsservice.service.StatementExportService.PeriodDocument;
import com.banking.accountsservice.service.StatementExportService.PostedEntry;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Lays a stored period statement out as an A4 PDF. It adds up nothing the document does not already hold. */
public final class StatementPdf {
    /** What the statement says about the account besides its postings. */
    public record AccountDetails(List<String> holder, String product, String bsb, String accountNumber) {}

    /** Statement dates are the customer's: the bank operates on Sydney time. */
    static final ZoneId ZONE = ZoneId.of("Australia/Sydney");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    private static final Color INK = new Color(0x1b, 0x2a, 0x33);
    private static final Color MUTED = new Color(0x5d, 0x66, 0x6b);
    private static final Color BRASS = new Color(0x8a, 0x6a, 0x2f);
    private static final Color LINE = new Color(0xdd, 0xd5, 0xc3);

    private static final float LEFT = 48;
    private static final float RIGHT = PDRectangle.A4.getWidth() - 48;
    private static final float BOTTOM = 78;
    private static final float DESCRIPTION = LEFT + 74;
    private static final float DEBIT = RIGHT - 160;
    private static final float CREDIT = RIGHT - 80;
    private static final float DESCRIPTION_WIDTH = DEBIT - 62 - DESCRIPTION;

    private final PDDocument pdf = new PDDocument();
    private final PDFont regular;
    private final PDFont bold = new PDType1Font(FontName.HELVETICA_BOLD);
    private final PeriodDocument statement;
    private final AccountDetails account;
    private PDPageContentStream page;
    private float y;

    private StatementPdf(PeriodDocument statement, AccountDetails account) throws IOException {
        this.statement = statement;
        this.account = account;
        // PDFBox ships this font. Names and references need more than the 14 built-in fonts can encode.
        try (InputStream font = PDDocument.class.getResourceAsStream(
                "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")) {
            regular = PDType0Font.load(pdf, font);
        }
    }

    public static byte[] render(PeriodDocument statement, AccountDetails account) {
        try {
            var pdf = new StatementPdf(statement, account);
            try (pdf.pdf) {
                return pdf.write();
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private byte[] write() throws IOException {
        pdf.getDocumentInformation().setTitle("Account statement");
        pdf.getDocumentInformation().setAuthor("Apex Bank");
        openPage();
        summary();
        tableHeading();
        BigDecimal balance = new BigDecimal(statement.openingBalance());
        row(day(statement.period().start()), "Opening balance", null, balance);
        for (PostedEntry entry : statement.entries()) {
            BigDecimal amount = new BigDecimal(entry.amount());
            balance = balance.add(amount);
            row(day(entry.postedAt()), describe(entry), amount, balance);
        }
        row(lastDay(), "Closing balance", null, new BigDecimal(statement.closingBalance()));
        page.close();
        footers();
        var out = new ByteArrayOutputStream();
        pdf.save(out);
        return out.toByteArray();
    }

    private void openPage() throws IOException {
        if (page != null) {
            page.close();
        }
        var next = new PDPage(PDRectangle.A4);
        pdf.addPage(next);
        page = new PDPageContentStream(pdf, next);
        y = PDRectangle.A4.getHeight() - 56;
        text(bold, 18, INK, LEFT, "Apex Bank");
        rightText(bold, 11, BRASS, RIGHT, "ACCOUNT STATEMENT");
        y -= 14;
        rule(LINE);
        y -= 26;
    }

    private void summary() throws IOException {
        float top = y;
        for (String line : account.holder()) {
            text(regular, 10.5f, INK, LEFT, fit(line, regular, 10.5f, 230));
            y -= 15;
        }
        float belowHolder = y;
        y = top;
        detail("Account", account.product());
        detail("BSB", account.bsb().replaceFirst("^(\\d{3})(\\d{3})$", "$1-$2"));
        detail("Account number", account.accountNumber());
        detail("Period", day(statement.period().start()) + " to " + lastDay());
        detail("Currency", statement.currency());
        y = Math.min(y, belowHolder) - 14;

        BigDecimal in = BigDecimal.ZERO;
        BigDecimal out = BigDecimal.ZERO;
        for (PostedEntry entry : statement.entries()) {
            BigDecimal amount = new BigDecimal(entry.amount());
            if (amount.signum() > 0) {
                in = in.add(amount);
            } else {
                out = out.subtract(amount);
            }
        }
        rule(LINE);
        y -= 18;
        String[][] totals = {
                {"Opening balance", money(new BigDecimal(statement.openingBalance()))},
                {"Total credits", money(in)},
                {"Total debits", money(out)},
                {"Closing balance", money(new BigDecimal(statement.closingBalance()))}};
        float width = (RIGHT - LEFT) / totals.length;
        for (int i = 0; i < totals.length; i++) {
            text(regular, 8.5f, MUTED, LEFT + i * width, totals[i][0]);
        }
        y -= 17;
        for (int i = 0; i < totals.length; i++) {
            text(bold, 13, INK, LEFT + i * width, totals[i][1]);
        }
        y -= 12;
        rule(LINE);
        y -= 28;
    }

    private void detail(String label, String value) throws IOException {
        text(regular, 9.5f, MUTED, 320, label);
        rightText(regular, 9.5f, INK, RIGHT, fit(value, regular, 9.5f, 150));
        y -= 15;
    }

    private void tableHeading() throws IOException {
        text(bold, 8.5f, MUTED, LEFT, "Date");
        text(bold, 8.5f, MUTED, DESCRIPTION, "Description");
        rightText(bold, 8.5f, MUTED, DEBIT, "Debit");
        rightText(bold, 8.5f, MUTED, CREDIT, "Credit");
        rightText(bold, 8.5f, MUTED, RIGHT, "Balance");
        y -= 7;
        rule(INK);
        y -= 15;
    }

    private void row(String day, String description, BigDecimal amount, BigDecimal balance) throws IOException {
        List<String> lines = wrap(description);
        if (y - 12f * (lines.size() - 1) < BOTTOM) {
            openPage();
            tableHeading();
        }
        text(regular, 9, INK, LEFT, day);
        if (amount != null) {
            rightText(regular, 9, INK, amount.signum() < 0 ? DEBIT : CREDIT, money(amount.abs()));
        }
        rightText(regular, 9, INK, RIGHT, money(balance));
        for (int i = 0; i < lines.size(); i++) {
            y -= i == 0 ? 0 : 12;
            text(regular, 9, INK, DESCRIPTION, lines.get(i));
        }
        y -= 6;
        rule(LINE);
        y -= 13;
    }

    private void footers() throws IOException {
        int pages = pdf.getNumberOfPages();
        for (int i = 0; i < pages; i++) {
            page = new PDPageContentStream(pdf, pdf.getPage(i), AppendMode.APPEND, true);
            y = 50;
            rule(LINE);
            y = 36;
            text(regular, 8, MUTED, LEFT, "Generated " + day(statement.generatedAt())
                    + ". Apex Bank is a demonstration. This is not a statement from a real bank.");
            rightText(regular, 8, MUTED, RIGHT, "Page " + (i + 1) + " of " + pages);
            page.close();
        }
    }

    /** The text recorded with the posting, or what its source says for postings that have none. */
    static String describe(PostedEntry entry) {
        if (entry.description() != null && !entry.description().isBlank()) {
            return entry.description();
        }
        boolean credit = !entry.amount().startsWith("-");
        return switch (entry.source()) {
            case "OPENING" -> "Opening deposit";
            case "INTEREST" -> credit ? "Interest earned" : "Interest charged";
            case "MAINT_FEE" -> "Account fee";
            case "FX_MOVEMENT" -> credit ? "Currency transfer in" : "Currency transfer out";
            case "OUTBOUND_PAYMENT" -> "Payment";
            case "REVERSAL" -> "Reversal";
            case "MANUAL_ADJUSTMENT", "GL_CONVERSION" -> "Balance adjustment";
            default -> credit ? "Deposit" : "Withdrawal";
        };
    }

    private List<String> wrap(String text) throws IOException {
        var lines = new ArrayList<String>();
        String rest = printable(text);
        while (width(rest, regular, 9) > DESCRIPTION_WIDTH && lines.size() < 3) {
            int end = rest.length();
            while (end > 1 && width(rest.substring(0, end), regular, 9) > DESCRIPTION_WIDTH) {
                int space = rest.lastIndexOf(' ', end - 1);
                end = space > 0 ? space : end - 1;
            }
            lines.add(rest.substring(0, end));
            rest = rest.substring(end).strip();
        }
        lines.add(fit(rest, regular, 9, DESCRIPTION_WIDTH));
        return lines;
    }

    private String fit(String text, PDFont font, float size, float width) throws IOException {
        String shown = printable(text);
        if (width(shown, font, size) <= width) {
            return shown;
        }
        while (!shown.isEmpty() && width(shown + "...", font, size) > width) {
            shown = shown.substring(0, shown.length() - 1);
        }
        return shown + "...";
    }

    /** Replaces characters the statement font has no glyph for, such as emoji, which would otherwise fail the PDF. */
    private String printable(String text) {
        var shown = new StringBuilder();
        text.codePoints().forEach(point -> {
            String character = Character.toString(point);
            try {
                regular.encode(character);
                shown.append(character);
            } catch (IOException | IllegalArgumentException missing) {
                shown.append('?');
            }
        });
        return shown.toString();
    }

    private static float width(String text, PDFont font, float size) throws IOException {
        return font.getStringWidth(text) / 1000 * size;
    }

    private void text(PDFont font, float size, Color color, float x, String text) throws IOException {
        page.beginText();
        page.setFont(font, size);
        page.setNonStrokingColor(color);
        page.newLineAtOffset(x, y);
        page.showText(text);
        page.endText();
    }

    private void rightText(PDFont font, float size, Color color, float right, String text) throws IOException {
        text(font, size, color, right - width(text, font, size), text);
    }

    private void rule(Color color) throws IOException {
        page.setStrokingColor(color);
        page.setLineWidth(0.6f);
        page.moveTo(LEFT, y);
        page.lineTo(RIGHT, y);
        page.stroke();
    }

    private static String day(OffsetDateTime time) {
        return DAY.format(time.atZoneSameInstant(ZONE));
    }

    /** The period's end is exclusive, so midnight on 1 December prints as 30 November. */
    private String lastDay() {
        return day(statement.period().end().minusNanos(1));
    }

    private static String money(BigDecimal amount) {
        String shown = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.ENGLISH)).format(amount.abs());
        return amount.signum() < 0 ? "-" + shown : shown;
    }
}
