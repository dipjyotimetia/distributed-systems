package com.banking.payments.iso20022;

import com.banking.payments.clearing.ClearingRecord;
import com.banking.payments.clearing.SettlementFile;
import org.w3c.dom.Element;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * camt.053.001.08 bank-to-customer statement, restricted to what outbound AUD settlement needs.
 *
 * <p>Profile:
 * <ul>
 *   <li>exactly one Stmt for one account (Acct/Id/Othr/Id, e.g. "062000-000001"; Acct/Ccy, when given, is
 *       AUD); its business date is the date of the closing booked balance (Bal CLBD), and
 *       ElctrncSeqNb (default 1) is the file sequence;</li>
 *   <li>a DBIT entry with Sts/Cd BOOK, AUD amount, AcctSvcrRef (the 12-character clearing reference) and
 *       NtryDtls/TxDtls/Refs/EndToEndId (the payment id as 32 hex digits) is an outbound settlement;</li>
 *   <li>CRDT entries and entries that are not BOOKed are ignored; reversals (RvslInd true) and any BOOK DBIT
 *       entry without usable references reject the whole statement so an operator looks at it;</li>
 *   <li>opening (OPBD) and closing (CLBD) balances, when both are given, must agree with the BOOK entries,
 *       and TxsSummry/TtlNtries/NbOfNtries must match the entry count when given.</li>
 * </ul>
 */
public final class Camt053 {
    public static final String NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:camt.053.001.08";
    public static final int MAX_BYTES = 8_388_608;

    private static final Pattern DIGITS = Pattern.compile("[0-9]{1,18}");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private Camt053() {}

    /** {@code account} is Acct/Id/Othr/Id as sent; the statement currency is always AUD (checked while parsing). */
    public record Statement(String msgId, String statementId, LocalDate businessDate, int sequence,
                            List<ClearingRecord> settlements, int ignoredEntries, String account) {
        /** True when the statement is for the given account, ignoring hyphens, spaces and case ("062000-000001"). */
        public boolean isForAccount(String expected) {
            return normalise(account).equals(normalise(expected));
        }

        private static String normalise(String value) {
            return value == null ? "" : value.replaceAll("[-\\s]", "").toUpperCase(java.util.Locale.ROOT);
        }

        public SettlementFile toSettlementFile() {
            return new SettlementFile(businessDate, sequence, settlements);
        }
    }

    public static Statement parse(byte[] xml) {
        var document = SecureXml.parse(xml, MAX_BYTES);
        Element report = SecureXml.required(SecureXml.root(document, NAMESPACE, "Document"), "BkToCstmrStmt");
        String msgId = SecureXml.requiredText(report, "GrpHdr", "MsgId");
        var statements = SecureXml.children(report, "Stmt");
        if (statements.size() != 1) throw new Iso20022Exception("Exactly one statement per message is supported");
        Element statement = statements.getFirst();
        String statementId = SecureXml.requiredText(statement, "Id");
        SecureXml.isoDateTime(SecureXml.requiredText(statement, "CreDtTm"), "Stmt/CreDtTm");
        int sequence = sequence(statement);
        String account = SecureXml.requiredText(statement, "Acct", "Id", "Othr", "Id");
        String accountCurrency = SecureXml.optionalText(statement, "Acct", "Ccy");
        if (accountCurrency != null && !"AUD".equals(accountCurrency)) {
            throw new Iso20022Exception("Only AUD statement accounts are supported");
        }

        LocalDate businessDate = null;
        BigDecimal opening = null;
        BigDecimal closing = null;
        for (Element balance : SecureXml.children(statement, "Bal")) {
            String type = SecureXml.optionalText(balance, "Tp", "CdOrPrtry", "Cd");
            if (!"CLBD".equals(type) && !"OPBD".equals(type)) continue;
            BigDecimal signed = signed(balance, "Bal");
            if (type.equals("CLBD")) {
                if (closing != null) throw new Iso20022Exception("Repeated closing balance");
                closing = signed;
                businessDate = SecureXml.isoDate(SecureXml.requiredText(balance, "Dt", "Dt"), "Bal/Dt/Dt");
            } else {
                if (opening != null) throw new Iso20022Exception("Repeated opening balance");
                opening = signed;
            }
        }
        if (businessDate == null) throw new Iso20022Exception("Missing closing booked balance (CLBD)");

        var settlements = new ArrayList<ClearingRecord>();
        BigDecimal movement = BigDecimal.ZERO;
        int ignored = 0;
        var entries = SecureXml.children(statement, "Ntry");
        String declared = SecureXml.optionalText(statement, "TxsSummry", "TtlNtries", "NbOfNtries");
        if (declared != null && (!DIGITS.matcher(declared).matches() || Long.parseLong(declared) != entries.size())) {
            throw new Iso20022Exception("NbOfNtries does not match the number of entries");
        }
        for (Element entry : entries) {
            if (!"BOOK".equals(SecureXml.optionalText(entry, "Sts", "Cd"))) {
                ignored++;
                continue;
            }
            if ("true".equals(SecureXml.optionalText(entry, "RvslInd"))) {
                throw new Iso20022Exception("Reversal entries are not supported");
            }
            BigDecimal amount = signed(entry, "Ntry");
            movement = movement.add(amount);
            if (amount.signum() > 0) { // CRDT: not an outbound settlement
                ignored++;
                continue;
            }
            Element refs = SecureXml.required(entry, "NtryDtls", "TxDtls", "Refs");
            var id = PaymentRefs.paymentId(SecureXml.requiredText(refs, "EndToEndId"));
            String uetr = SecureXml.optionalText(refs, "UETR");
            if (uetr != null && !uetr.equals(id.toString())) throw new Iso20022Exception("UETR does not match EndToEndId");
            long minor = SecureXml.audMinor(SecureXml.required(entry, "Amt"), ClearingRecord.MAX_AMOUNT_MINOR, "Ntry/Amt");
            settlements.add(new ClearingRecord(ClearingRecord.Kind.SETTLED, id, minor,
                    PaymentRefs.clearingReference(SecureXml.optionalText(entry, "AcctSvcrRef"))));
        }
        if (opening != null && closing != null && opening.add(movement).compareTo(closing) != 0) {
            throw new Iso20022Exception("Closing balance does not equal opening balance plus entries");
        }
        if (settlements.size() > SettlementFile.MAX_RECORDS) throw new Iso20022Exception("Too many entries");
        return new Statement(msgId, statementId, businessDate, sequence, List.copyOf(settlements), ignored, account);
    }

    private static int sequence(Element statement) {
        String value = SecureXml.optionalText(statement, "ElctrncSeqNb");
        if (value == null) return 1;
        if (!value.matches("[0-9]{1,6}") || Integer.parseInt(value) < 1) throw new Iso20022Exception("Invalid ElctrncSeqNb");
        return Integer.parseInt(value);
    }

    /** CRDT is positive, DBIT negative. A zero amount is rejected like any non-positive payment amount. */
    private static BigDecimal signed(Element parent, String where) {
        Element amount = SecureXml.required(parent, "Amt");
        if (!"AUD".equals(amount.getAttribute("Ccy"))) throw new Iso20022Exception("Only AUD is supported in " + where);
        String text = SecureXml.text(amount);
        BigDecimal value;
        try {
            value = new BigDecimal(text);
        } catch (NumberFormatException invalid) {
            throw new Iso20022Exception("Invalid amount in " + where, invalid);
        }
        if (value.signum() < 0 || value.scale() > 2 || text.contains("e") || text.contains("E")) {
            throw new Iso20022Exception("Invalid amount in " + where);
        }
        return switch (SecureXml.requiredText(parent, "CdtDbtInd")) {
            case "CRDT" -> value;
            case "DBIT" -> value.negate();
            default -> throw new Iso20022Exception("Invalid CdtDbtInd in " + where);
        };
    }

    /**
     * Builds the statement a clearing agent would send for one business date: all outbound settlements as
     * BOOK DBIT entries, with an opening balance of zero so the closing balance is the total debited.
     *
     * @param account account identifier written to Acct/Id/Othr/Id, e.g. "062000-000001"
     */
    public static byte[] build(SettlementFile file, Instant createdAt, String account) {
        String stamp = STAMP.format(createdAt.atOffset(ZoneOffset.UTC).withNano(0));
        String date = file.businessDate().toString();
        String id = "STMT" + date.replace("-", "") + "%06d".formatted(file.sequence());
        var xml = new XmlOut(NAMESPACE, "Document").open("BkToCstmrStmt");
        xml.open("GrpHdr").text("MsgId", id).text("CreDtTm", stamp).close();
        xml.open("Stmt").text("Id", id).text("ElctrncSeqNb", Integer.toString(file.sequence())).text("CreDtTm", stamp);
        xml.open("Acct").open("Id").open("Othr").text("Id", account).close().close().text("Ccy", "AUD").close();
        balance(xml, "OPBD", 0, date);
        balance(xml, "CLBD", file.totalMinor(), date);
        xml.open("TxsSummry").open("TtlNtries").text("NbOfNtries", Integer.toString(file.records().size())).close().close();
        for (ClearingRecord record : file.records()) {
            String e2e = PaymentRefs.endToEndId(record.paymentId());
            xml.open("Ntry")
                    .text("Amt", SecureXml.major(record.amountMinor()), "Ccy", "AUD")
                    .text("CdtDbtInd", "DBIT")
                    .open("Sts").text("Cd", "BOOK").close()
                    .open("BookgDt").text("Dt", date).close()
                    .open("ValDt").text("Dt", date).close()
                    .text("AcctSvcrRef", record.identifier())
                    .open("BkTxCd").open("Prtry").text("Cd", "NPP-OUTBOUND").close().close()
                    .open("NtryDtls").open("TxDtls").open("Refs").text("EndToEndId", e2e);
            if (PaymentRefs.hasUetr(record.paymentId())) xml.text("UETR", record.paymentId().toString());
            xml.close().close().close().close();
        }
        xml.close();
        xml.close();
        return xml.finish();
    }

    private static void balance(XmlOut xml, String type, long minor, String date) {
        xml.open("Bal").open("Tp").open("CdOrPrtry").text("Cd", type).close().close()
                .text("Amt", SecureXml.major(minor), "Ccy", "AUD")
                .text("CdtDbtInd", type.equals("CLBD") && minor > 0 ? "DBIT" : "CRDT")
                .open("Dt").text("Dt", date).close().close();
    }
}
