package com.banking.payments.iso20022;

import com.banking.payments.PaymentStore.Instruction;
import com.banking.payments.clearing.ClearingRecord;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Strict reader for pain.001.001.09 (customer credit transfer initiation), mapped onto the existing
 * outbound AUD payment model.
 *
 * <p>Accepted profile (anything else is rejected, not guessed at):
 * <ul>
 *   <li>one or more PmtInf blocks with PmtMtd TRF, at most {@value #MAX_TRANSACTIONS} transactions in total;</li>
 *   <li>debtor account: DbtrAcct/Id/Othr/Id holding the banking account id (digits);</li>
 *   <li>creditor: CdtrAcct/Id/Othr/Id as "BSB-account" (e.g. 062000-123456, 12 digits once the hyphens are
 *       removed, the BSB optionally cross-checked against CdtrAgt), or a 12-character clearing destination
 *       with SchmeNm/Prtry = {@value #DESTINATION_SCHEME};</li>
 *   <li>InstdAmt in AUD with at most two decimals; GrpHdr/NbOfTxs and CtrlSum, when present, must agree.
 *       RmtInf/Ustrd lines of up to 140 characters each are kept, joined by a space, at most ten full lines;</li>
 *   <li>ReqdExctnDt on or before today (settlement zone). Payments execute on receipt; there is no scheduler
 *       for warehoused (future-dated) payments, so a future date is rejected as a whole message rather than
 *       executed early ({@link #requireExecutable}).</li>
 * </ul>
 * The 12-character destination of the clearing interchange is what limits BSB accounts to 6-digit account
 * numbers; longer account numbers must be given through a clearing destination.
 */
public final class Pain001Parser {
    public static final String NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:pain.001.001.09";
    public static final String DESTINATION_SCHEME = "CLEARING_DEST";
    public static final int MAX_BYTES = 1_048_576;
    public static final int MAX_TRANSACTIONS = 100;
    public static final String KEY_PREFIX = "iso:";

    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9._-]{1,35}");
    private static final Pattern DIGITS = Pattern.compile("[0-9]{1,18}");
    private static final Pattern BSB_ACCOUNT = Pattern.compile("([0-9]{3}-?[0-9]{3})-?([0-9]{6})");
    private static final Pattern DESTINATION = Pattern.compile("[A-Z0-9]{12}");

    private Pain001Parser() {}

    public record Transaction(String endToEndId, Instruction instruction) {}

    /**
     * msgId is validated to be usable inside an idempotency key. Keys are {@code iso:MsgId:EndToEndId}; the
     * JSON API refuses client keys that start with {@value #KEY_PREFIX}, so the two namespaces cannot collide.
     */
    public record Message(String msgId, List<Transaction> transactions, LocalDate latestExecutionDate) {
        public String idempotencyKey(Transaction transaction) {
            return KEY_PREFIX + msgId + ":" + transaction.endToEndId();
        }
    }

    public static Message parse(byte[] xml) {
        var document = SecureXml.parse(xml, MAX_BYTES);
        Element initiation = SecureXml.required(SecureXml.root(document, NAMESPACE, "Document"), "CstmrCdtTrfInitn");
        Element header = SecureXml.required(initiation, "GrpHdr");
        String msgId = reference(SecureXml.requiredText(header, "MsgId"), "GrpHdr/MsgId");
        SecureXml.isoDateTime(SecureXml.requiredText(header, "CreDtTm"), "GrpHdr/CreDtTm");

        var transactions = new ArrayList<Transaction>();
        var endToEnd = new HashSet<String>();
        long total = 0;
        LocalDate latestExecution = LocalDate.MIN;
        var blocks = SecureXml.children(initiation, "PmtInf");
        if (blocks.isEmpty()) throw new Iso20022Exception("Missing element PmtInf");
        for (Element block : blocks) {
            long accountId = debtorAccount(block);
            if (!"TRF".equals(SecureXml.requiredText(block, "PmtMtd"))) throw new Iso20022Exception("Only PmtMtd TRF is supported");
            Element executionDate = SecureXml.required(block, "ReqdExctnDt");
            String date = SecureXml.optionalText(executionDate, "Dt");
            LocalDate requested;
            if (date != null) {
                requested = SecureXml.isoDate(date, "ReqdExctnDt/Dt");
            } else {
                String dateTime = SecureXml.requiredText(executionDate, "DtTm");
                SecureXml.isoDateTime(dateTime, "ReqdExctnDt/DtTm");
                // The calendar date as the sender wrote it (ISO date-times start with yyyy-MM-dd).
                requested = SecureXml.isoDate(dateTime.substring(0, Math.min(10, dateTime.length())), "ReqdExctnDt/DtTm");
            }
            if (requested.isAfter(latestExecution)) latestExecution = requested;

            var items = SecureXml.children(block, "CdtTrfTxInf");
            if (items.isEmpty()) throw new Iso20022Exception("Missing element CdtTrfTxInf");
            long blockTotal = 0;
            for (Element item : items) {
                String e2e = reference(SecureXml.requiredText(item, "PmtId", "EndToEndId"), "PmtId/EndToEndId");
                if (!endToEnd.add(e2e)) throw new Iso20022Exception("Duplicate EndToEndId within message");
                long minor = SecureXml.audMinor(SecureXml.required(item, "Amt", "InstdAmt"), ClearingRecord.MAX_AMOUNT_MINOR, "Amt/InstdAmt");
                blockTotal += minor;
                transactions.add(new Transaction(e2e, new Instruction(accountId, destination(item), minor, remittance(item))));
                if (transactions.size() > MAX_TRANSACTIONS) throw new Iso20022Exception("Too many transactions in one message");
            }
            checkControl(block, items.size(), blockTotal, "PmtInf");
            total += blockTotal;
        }
        checkControl(header, transactions.size(), total, "GrpHdr");
        return new Message(msgId, List.copyOf(transactions), latestExecution);
    }

    /**
     * Rejects a message with any ReqdExctnDt after {@code today}: payments are executed on receipt and
     * future-dated (warehoused) payments are not supported, so honouring the date means refusing it.
     */
    public static void requireExecutable(Message message, LocalDate today) {
        if (message.latestExecutionDate().isAfter(today)) {
            throw new Iso20022Exception("Future-dated ReqdExctnDt " + message.latestExecutionDate()
                    + " is not supported; resubmit on or after the requested execution date");
        }
    }

    private static void checkControl(Element element, int count, long totalMinor, String where) {
        String declaredCount = SecureXml.optionalText(element, "NbOfTxs");
        if (where.equals("GrpHdr") && declaredCount == null) throw new Iso20022Exception("Missing element GrpHdr/NbOfTxs");
        if (declaredCount != null && (!DIGITS.matcher(declaredCount).matches() || Long.parseLong(declaredCount) != count)) {
            throw new Iso20022Exception("NbOfTxs does not match the number of transactions in " + where);
        }
        String declaredSum = SecureXml.optionalText(element, "CtrlSum");
        if (declaredSum != null) {
            try {
                if (new BigDecimal(declaredSum).compareTo(BigDecimal.valueOf(totalMinor, 2)) != 0) throw new NumberFormatException();
            } catch (NumberFormatException mismatch) {
                throw new Iso20022Exception("CtrlSum does not match the transaction amounts in " + where, mismatch);
            }
        }
    }

    private static long debtorAccount(Element block) {
        String id = SecureXml.requiredText(block, "DbtrAcct", "Id", "Othr", "Id");
        String currency = SecureXml.optionalText(block, "DbtrAcct", "Ccy");
        if (currency != null && !"AUD".equals(currency)) throw new Iso20022Exception("Only AUD debtor accounts are supported");
        if (!DIGITS.matcher(id).matches() || Long.parseLong(id) < 1) throw new Iso20022Exception("Invalid debtor account id");
        return Long.parseLong(id);
    }

    private static String destination(Element item) {
        Element other = SecureXml.required(item, "CdtrAcct", "Id", "Othr");
        String id = SecureXml.requiredText(other, "Id");
        if (DESTINATION_SCHEME.equals(SecureXml.optionalText(other, "SchmeNm", "Prtry"))) {
            if (!DESTINATION.matcher(id).matches()) throw new Iso20022Exception("Invalid clearing destination");
            return id;
        }
        var match = BSB_ACCOUNT.matcher(id);
        if (!match.matches()) throw new Iso20022Exception("Creditor account must be BSB-account with a 6-digit account number");
        String bsb = match.group(1).replace("-", "");
        String agent = SecureXml.optionalText(item, "CdtrAgt", "FinInstnId", "ClrSysMmbId", "MmbId");
        if (agent != null && !agent.replace("-", "").equals(bsb)) throw new Iso20022Exception("CdtrAgt BSB does not match creditor account");
        return bsb + match.group(2);
    }

    /** Each Ustrd line may hold up to 140 characters; the lines are stored joined with a space. */
    private static String remittance(Element item) {
        var lines = new ArrayList<String>();
        try {
            for (Element info : SecureXml.children(item, "RmtInf")) {
                for (Element line : SecureXml.children(info, "Ustrd")) {
                    // Text only. An unknown child such as xi:include is ignored, not fetched.
                    String text = Instruction.normalizeRemittanceLine(textOnly(line));
                    if (!text.isEmpty()) lines.add(text);
                }
            }
            return Instruction.normalizeRemittance(String.join(" ", lines));
        } catch (IllegalArgumentException invalid) {
            throw new Iso20022Exception(invalid.getMessage(), invalid);
        }
    }

    private static String textOnly(Element element) {
        var text = new StringBuilder();
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE) {
                text.append(node.getNodeValue());
            }
        }
        return text.toString().trim();
    }

    private static String reference(String value, String field) {
        if (!REFERENCE.matcher(value).matches()) throw new Iso20022Exception("Invalid reference in " + field);
        return value;
    }
}
