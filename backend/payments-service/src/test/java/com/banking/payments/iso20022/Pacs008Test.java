package com.banking.payments.iso20022;

import com.banking.payments.clearing.ClearingRecord;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Pacs008Test {
    private static final UUID ID = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");
    private static final Instant NOW = Instant.parse("2026-11-20T01:15:00Z");

    private static String sample() throws IOException {
        try (var in = Pacs008Test.class.getResourceAsStream("/iso20022/pacs.008.001.08-sample.xml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static byte[] bytes(String xml) {
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void readsTheSampleMessage() throws Exception {
        assertEquals(new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, ID, 2550, "033001654321"),
                Pacs008.parse(bytes(sample())));
    }

    @Test
    void roundTripsDigitAndAlphanumericDestinations() {
        for (String destination : new String[] {"033001654321", "DEST00000001", "SILENT000001"}) {
            var record = new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, ID, 123456789, destination);
            byte[] xml = Pacs008.build(record, NOW, LocalDate.of(2026, 11, 20), "062000", "Test Originator Bank");
            assertEquals(record, Pacs008.parse(xml));
        }
    }

    @Test
    void buildsTheDocumentedStructureForABsbDestination() throws Exception {
        var record = new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, ID, 2550, "033001654321");
        String xml = new String(Pacs008.build(record, NOW, LocalDate.of(2026, 11, 20), "062000", " Test Originator Bank "),
                StandardCharsets.UTF_8);
        // The debtor is the paying customer, whose name the instruction does not carry. The configured name is the
        // sending institution's, so it belongs to the debtor agent, after its clearing system member id.
        String debtor = xml.substring(xml.indexOf("<Dbtr>"), xml.indexOf("</Dbtr>"));
        assertTrue(debtor.contains("<Nm>NOTPROVIDED</Nm>"), debtor);
        String debtorAgent = xml.substring(xml.indexOf("<DbtrAgt>"), xml.indexOf("</DbtrAgt>"));
        assertTrue(debtorAgent.contains("<Nm>Test Originator Bank</Nm>"), debtorAgent);
        assertTrue(debtorAgent.indexOf("</ClrSysMmbId>") < debtorAgent.indexOf("<Nm>"), debtorAgent);
        assertTrue(!xml.substring(xml.indexOf("<CdtrAgt>"), xml.indexOf("</CdtrAgt>")).contains("<Nm>"));
        String unnamed = new String(Pacs008.build(record, NOW, LocalDate.of(2026, 11, 20), "062000", "  "),
                StandardCharsets.UTF_8);
        assertTrue(!unnamed.substring(unnamed.indexOf("<DbtrAgt>"), unnamed.indexOf("</DbtrAgt>")).contains("<Nm>"));
        assertTrue(unnamed.substring(unnamed.indexOf("<Dbtr>"), unnamed.indexOf("</Dbtr>")).contains("<Nm>NOTPROVIDED</Nm>"));

        assertTrue(xml.contains("xmlns=\"urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08\""));
        assertTrue(xml.contains("<NbOfTxs>1</NbOfTxs>"));
        assertTrue(xml.contains("<IntrBkSttlmAmt Ccy=\"AUD\">25.50</IntrBkSttlmAmt>"));
        assertTrue(xml.contains("<EndToEndId>0a1b2c3d4e5f4a6b8c7d9e0f1a2b3c4d</EndToEndId>"));
        assertTrue(xml.contains("<UETR>0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d</UETR>"));
        assertTrue(xml.contains("<Cd>AUBSB</Cd>"));
        assertTrue(xml.contains("<MmbId>062000</MmbId>"), "debtor agent");
        assertTrue(xml.contains("<MmbId>033001</MmbId>"), "creditor agent BSB from the destination");
        assertTrue(xml.contains("<CreDtTm>2026-11-20T01:15:00Z</CreDtTm>"));
        // The element order in the sample (which follows the schema sequence) is the one we emit.
        int[] order = {xml.indexOf("<PmtId>"), xml.indexOf("<IntrBkSttlmAmt"), xml.indexOf("<ChrgBr>"),
                xml.indexOf("<Dbtr>"), xml.indexOf("<DbtrAcct>"), xml.indexOf("<DbtrAgt>"), xml.indexOf("<CdtrAgt>"),
                xml.indexOf("<Cdtr>"), xml.indexOf("<CdtrAcct>")};
        for (int index = 1; index < order.length; index++) assertTrue(order[index - 1] < order[index], "order at " + index);
    }

    @Test
    void usesTheUetrOnlyForVersion4Ids() {
        UUID notV4 = UUID.fromString("11111111-2222-1333-8444-555555555555");
        var record = new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, notV4, 100, "DEST00000001");
        String xml = new String(Pacs008.build(record, NOW, LocalDate.of(2026, 11, 20), "062000", "X"), StandardCharsets.UTF_8);
        assertTrue(!xml.contains("UETR"));
        assertEquals(record, Pacs008.parse(xml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void escapesTextAndRefusesRepliesAndBadBsb() {
        var record = new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, ID, 100, "DEST00000001");
        String xml = new String(Pacs008.build(record, NOW, LocalDate.of(2026, 11, 20), "062000", "A & <B>"), StandardCharsets.UTF_8);
        assertTrue(xml.contains("A &amp; &lt;B&gt;"));
        assertEquals(record, Pacs008.parse(xml.getBytes(StandardCharsets.UTF_8)));

        var settled = new ClearingRecord(ClearingRecord.Kind.SETTLED, ID, 100, "C00000000001");
        assertThrows(IllegalArgumentException.class,
                () -> Pacs008.build(settled, NOW, LocalDate.of(2026, 11, 20), "062000", "X"));
        assertThrows(IllegalArgumentException.class,
                () -> Pacs008.build(record, NOW, LocalDate.of(2026, 11, 20), "06200", "X"));
        assertThrows(IllegalArgumentException.class,
                () -> Pacs008.build(record, NOW, LocalDate.of(2026, 11, 20), "062000", "N".repeat(141)));
        assertThrows(IllegalArgumentException.class, () -> Pacs008.originatorName("Test\u0007Bank"));
        assertEquals("N".repeat(140), Pacs008.originatorName("N".repeat(140)));
        assertEquals(null, Pacs008.originatorName(" "));
    }

    @Test
    void rejectsMalformedMessages() throws Exception {
        for (String broken : new String[] {
                sample().replace("pacs.008.001.08", "pacs.008.001.02"),
                sample().replace("<NbOfTxs>1</NbOfTxs>", "<NbOfTxs>2</NbOfTxs>"),
                sample().replace("Ccy=\"AUD\">25.50</IntrBkSttlmAmt>", "Ccy=\"NZD\">25.50</IntrBkSttlmAmt>"),
                sample().replace("<EndToEndId>0a1b2c3d4e5f4a6b8c7d9e0f1a2b3c4d</EndToEndId>", "<EndToEndId>not-a-payment</EndToEndId>"),
                sample().replace("<UETR>0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d</UETR>", "<UETR>11111111-2222-4333-8444-555555555555</UETR>"),
                sample().replace("<Id>033001654321</Id>", "<Id>short</Id>"),
                sample().replace("<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
                        "<?xml version=\"1.0\"?><!DOCTYPE Document [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>")}) {
            assertThrows(Iso20022Exception.class, () -> Pacs008.parse(bytes(broken)));
        }
    }
}
