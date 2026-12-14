package com.banking.payments.iso20022;

import com.banking.payments.clearing.ClearingRecord;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * pacs.002.001.10 FI-to-FI payment status report for one clearing reply.
 *
 * <p>ACCEPTED is {@code ACSP}, SETTLED is {@code ACSC} and REJECTED is {@code RJCT}. The fixed-width
 * reply does not carry a reason, so a rejection uses {@code MS03} (reason not specified). The
 * 12-character clearing reference is {@code AcctSvcrRef}. The payment id travels the same way as in
 * pacs.008: 32 hex digits in {@code OrgnlEndToEndId}, and a version-4 UUID also in {@code OrgnlUETR}.
 */
public final class Pacs002 {
    public static final String NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:pacs.002.001.10";

    private Pacs002() {}

    public static byte[] build(ClearingRecord reply, Instant createdAt) {
        if (reply.kind() == ClearingRecord.Kind.INSTRUCTION) {
            throw new IllegalArgumentException("Only replies are sent as pacs.002");
        }
        UUID id = reply.paymentId();
        String e2e = PaymentRefs.endToEndId(id);
        var xml = new XmlOut(NAMESPACE, "Document").open("FIToFIPmtStsRpt");
        // Each status report is its own message: an ACCEPTED and a SETTLED report for one payment need distinct MsgIds.
        xml.open("GrpHdr")
                .text("MsgId", UUID.randomUUID().toString().replace("-", ""))
                .text("CreDtTm", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(createdAt.atOffset(ZoneOffset.UTC).withNano(0)))
                .close();
        xml.open("TxInfAndSts")
                .text("OrgnlEndToEndId", e2e);
        if (PaymentRefs.hasUetr(id)) xml.text("OrgnlUETR", id.toString());
        xml.text("TxSts", status(reply.kind()));
        if (reply.kind() == ClearingRecord.Kind.REJECTED) {
            xml.open("StsRsnInf").open("Rsn").text("Cd", "MS03").close().close();
        }
        xml.text("AcctSvcrRef", reply.identifier());
        xml.open("OrgnlTxRef")
                .text("IntrBkSttlmAmt", SecureXml.major(reply.amountMinor()), "Ccy", "AUD")
                .close();
        xml.close();
        xml.close();
        return xml.finish();
    }

    /** Reads one status report back into the clearing reply it reports. */
    public static ClearingRecord parse(byte[] xml) {
        var document = SecureXml.parse(xml, Pacs008.MAX_BYTES);
        var report = SecureXml.required(SecureXml.root(document, NAMESPACE, "Document"), "FIToFIPmtStsRpt");
        if (SecureXml.children(report, "TxInfAndSts").size() != 1) {
            throw new Iso20022Exception("Exactly one transaction status is required");
        }
        var item = SecureXml.children(report, "TxInfAndSts").getFirst();
        UUID id = PaymentRefs.paymentId(SecureXml.requiredText(item, "OrgnlEndToEndId"));
        String uetr = SecureXml.optionalText(item, "OrgnlUETR");
        if (uetr != null && !uetr.equals(id.toString())) throw new Iso20022Exception("UETR does not match EndToEndId");
        ClearingRecord.Kind kind = kind(SecureXml.requiredText(item, "TxSts"));
        if (kind == ClearingRecord.Kind.REJECTED && SecureXml.optionalText(item, "StsRsnInf", "Rsn", "Cd") == null) {
            throw new Iso20022Exception("A rejection needs a status reason");
        }
        String reference = PaymentRefs.clearingReference(SecureXml.requiredText(item, "AcctSvcrRef"));
        long minor = SecureXml.audMinor(SecureXml.required(item, "OrgnlTxRef", "IntrBkSttlmAmt"),
                ClearingRecord.MAX_AMOUNT_MINOR, "IntrBkSttlmAmt");
        return new ClearingRecord(kind, id, minor, reference);
    }

    private static String status(ClearingRecord.Kind kind) {
        return switch (kind) {
            case ACCEPTED -> "ACSP";
            case SETTLED -> "ACSC";
            case REJECTED -> "RJCT";
            case INSTRUCTION -> throw new IllegalArgumentException("Only replies are sent as pacs.002");
        };
    }

    private static ClearingRecord.Kind kind(String status) {
        return switch (status) {
            case "ACSP" -> ClearingRecord.Kind.ACCEPTED;
            case "ACSC" -> ClearingRecord.Kind.SETTLED;
            case "RJCT" -> ClearingRecord.Kind.REJECTED;
            default -> throw new Iso20022Exception("Unsupported transaction status " + status);
        };
    }
}
