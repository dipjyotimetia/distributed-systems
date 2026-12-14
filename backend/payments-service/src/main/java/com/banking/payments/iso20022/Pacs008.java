package com.banking.payments.iso20022;

import com.banking.payments.clearing.ClearingRecord;
import org.w3c.dom.Element;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * pacs.008.001.08 FI-to-FI customer credit transfer for one outbound AUD instruction.
 *
 * <p>The clearing instruction only carries the payment id, amount and 12-character destination, so the
 * debtor (the paying customer) and creditor names are "NOTPROVIDED" (the ISO convention for an absent
 * mandatory value). The debtor agent is the configured originating BSB and, when one is configured, the
 * sending institution's name in DbtrAgt/FinInstnId/Nm. The destination travels verbatim in
 * CdtrAcct/Id/Othr/Id, so the reader recovers it exactly; when it is all digits it is also split into a
 * BSB (CdtrAgt, clearing system AUBSB) and an account number, which is how NPP/BECS participants route.
 * Replies are pacs.002 when the transport format is pacs.008. This class only covers the outbound instruction.
 */
public final class Pacs008 {
    public static final String NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08";
    public static final int MAX_BYTES = 65_536;

    private static final String NOT_PROVIDED = "NOTPROVIDED";
    private static final Pattern DESTINATION = Pattern.compile("[A-Z0-9]{12}");
    private static final Pattern DIGITS12 = Pattern.compile("[0-9]{12}");
    private static final Pattern BSB = Pattern.compile("[0-9]{6}");

    private Pacs008() {}

    /**
     * @param originatorBsb six digits identifying the sending institution (DbtrAgt)
     * @param originatorName the sending institution's name (DbtrAgt/FinInstnId/Nm); blank leaves it out
     */
    public static byte[] build(ClearingRecord instruction, Instant createdAt, LocalDate settlementDate,
                               String originatorBsb, String originatorName) {
        if (instruction.kind() != ClearingRecord.Kind.INSTRUCTION) {
            throw new IllegalArgumentException("Only instructions are sent as pacs.008");
        }
        if (!BSB.matcher(originatorBsb).matches()) throw new IllegalArgumentException("Originator BSB must be six digits");
        String institution = originatorName(originatorName);
        UUID id = instruction.paymentId();
        String e2e = PaymentRefs.endToEndId(id);
        String destination = instruction.identifier();
        String amount = SecureXml.major(instruction.amountMinor());

        var xml = new XmlOut(NAMESPACE, "Document").open("FIToFICstmrCdtTrf");
        xml.open("GrpHdr")
                .text("MsgId", e2e)
                .text("CreDtTm", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(createdAt.atOffset(ZoneOffset.UTC).withNano(0)))
                .text("NbOfTxs", "1")
                .text("TtlIntrBkSttlmAmt", amount, "Ccy", "AUD")
                .text("IntrBkSttlmDt", settlementDate.toString())
                .open("SttlmInf").text("SttlmMtd", "CLRG").close()
                .close();
        xml.open("CdtTrfTxInf");
        xml.open("PmtId").text("InstrId", e2e).text("EndToEndId", e2e).text("TxId", e2e);
        if (PaymentRefs.hasUetr(id)) xml.text("UETR", id.toString());
        xml.close();
        xml.text("IntrBkSttlmAmt", amount, "Ccy", "AUD");
        xml.text("ChrgBr", "SLEV");
        xml.open("Dbtr").text("Nm", NOT_PROVIDED).close();
        xml.open("DbtrAcct").open("Id").open("Othr").text("Id", NOT_PROVIDED).close().close().close();
        agent(xml, "DbtrAgt", originatorBsb, institution);
        if (DIGITS12.matcher(destination).matches()) agent(xml, "CdtrAgt", destination.substring(0, 6), null);
        else xml.open("CdtrAgt").open("FinInstnId").open("Othr").text("Id", destination).close().close().close();
        xml.open("Cdtr").text("Nm", NOT_PROVIDED).close();
        xml.open("CdtrAcct").open("Id").open("Othr").text("Id", destination).close().close().close();
        xml.close();
        xml.close();
        return xml.finish();
    }

    /**
     * The sending institution's name, trimmed, or null when it is blank (the name is then left out).
     * FinInstnId/Nm is Max140Text; a longer name or one with a control character is refused.
     */
    public static String originatorName(String name) {
        if (name == null || name.isBlank()) return null;
        String trimmed = name.trim();
        if (trimmed.length() > 140 || trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Originator name must be at most 140 characters with no control characters");
        }
        return trimmed;
    }

    /** FinInstnId: ClrSysMmbId, then Nm (schema order BICFI, ClrSysMmbId, LEI, Nm, PstlAdr, Othr). */
    private static void agent(XmlOut xml, String name, String bsb, String institutionName) {
        xml.open(name).open("FinInstnId").open("ClrSysMmbId")
                .open("ClrSysId").text("Cd", "AUBSB").close()
                .text("MmbId", bsb)
                .close();
        if (institutionName != null) xml.text("Nm", institutionName);
        xml.close().close();
    }

    /** Reads one instruction back; rejects anything that is not exactly one AUD credit transfer. */
    public static ClearingRecord parse(byte[] xml) {
        var document = SecureXml.parse(xml, MAX_BYTES);
        Element transfer = SecureXml.required(SecureXml.root(document, NAMESPACE, "Document"), "FIToFICstmrCdtTrf");
        if (!"1".equals(SecureXml.requiredText(transfer, "GrpHdr", "NbOfTxs"))
                || SecureXml.children(transfer, "CdtTrfTxInf").size() != 1) {
            throw new Iso20022Exception("Exactly one credit transfer is required");
        }
        Element item = SecureXml.children(transfer, "CdtTrfTxInf").getFirst();
        UUID id = PaymentRefs.paymentId(SecureXml.requiredText(item, "PmtId", "EndToEndId"));
        String uetr = SecureXml.optionalText(item, "PmtId", "UETR");
        if (uetr != null && !uetr.equals(id.toString())) throw new Iso20022Exception("UETR does not match EndToEndId");
        long minor = SecureXml.audMinor(SecureXml.required(item, "IntrBkSttlmAmt"), ClearingRecord.MAX_AMOUNT_MINOR, "IntrBkSttlmAmt");
        String destination = SecureXml.requiredText(item, "CdtrAcct", "Id", "Othr", "Id");
        if (!DESTINATION.matcher(destination).matches()) throw new Iso20022Exception("Invalid creditor account");
        return new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, id, minor, destination);
    }
}
