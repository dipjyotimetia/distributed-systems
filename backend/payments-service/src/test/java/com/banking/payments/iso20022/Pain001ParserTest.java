package com.banking.payments.iso20022;

import com.banking.payments.PaymentStore.Instruction;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Pain001ParserTest {
    static String sample() throws IOException {
        try (var in = Pain001ParserTest.class.getResourceAsStream("/iso20022/pain.001.001.09-sample.xml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Iso20022Exception reject(String xml) {
        return assertThrows(Iso20022Exception.class, () -> Pain001Parser.parse(xml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void mapsTheSampleOntoPaymentInstructions() throws Exception {
        var message = Pain001Parser.parse(sample().getBytes(StandardCharsets.UTF_8));

        assertEquals("MSG-2026-11-20-0001", message.msgId());
        assertEquals(2, message.transactions().size());
        var first = message.transactions().get(0);
        assertEquals("INV-1001", first.endToEndId());
        // BSB 033-001 (hyphen in CdtrAgt, none in the account) + 6-digit account number
        assertEquals(new Instruction(10, "033001654321", 2550, null, "Alice & Sons", "Invoice 1001"), first.instruction());
        var second = message.transactions().get(1);
        assertEquals(new Instruction(10, "DEST00000001", 10000, null, "Bob", ""), second.instruction());
        assertEquals("iso:MSG-2026-11-20-0001:INV-1002", message.idempotencyKey(second));
        assertEquals(java.time.LocalDate.parse("2026-11-20"), first.requestedExecution());
        assertEquals(java.time.LocalDate.parse("2026-11-20"), second.requestedExecution());
    }

    @Test
    void keepsEveryRemittanceLineOfUpTo140Characters() throws Exception {
        String first = "a".repeat(100);
        String second = "b".repeat(100);
        String xml = sample().replace("<Ustrd>Invoice 1001</Ustrd>",
                "<Ustrd>" + first + "</Ustrd><Ustrd>" + second + "</Ustrd>");
        var instruction = Pain001Parser.parse(xml.getBytes(StandardCharsets.UTF_8)).transactions().get(0).instruction();
        assertEquals(first + " " + second, instruction.remittanceInformation());
    }

    @Test
    void collapsesWhitespaceInAPrettyPrintedRemittanceLine() throws Exception {
        String xml = sample().replace("<Ustrd>Invoice 1001</Ustrd>",
                "<Ustrd>\n            Invoice\n\t\t1001   for March\n          </Ustrd>");
        var instruction = Pain001Parser.parse(xml.getBytes(StandardCharsets.UTF_8)).transactions().get(0).instruction();
        assertEquals("Invoice 1001 for March", instruction.remittanceInformation());

        // Indentation does not count toward the 140-character line limit.
        String wrapped = sample().replace("<Ustrd>Invoice 1001</Ustrd>",
                "<Ustrd>" + "x".repeat(70) + "\n" + " ".repeat(40) + "y".repeat(69) + "</Ustrd>");
        assertEquals(140, Pain001Parser.parse(wrapped.getBytes(StandardCharsets.UTF_8)).transactions().get(0)
                .instruction().remittanceInformation().length());
    }

    @Test
    void remittanceLongerThan140CharactersIsRejected() throws Exception {
        String xml = sample().replace("<Ustrd>Invoice 1001</Ustrd>", "<Ustrd>" + "x".repeat(141) + "</Ustrd>");
        Iso20022Exception error = reject(xml);
        assertTrue(error.getMessage().contains("too long"));

        // Ten full lines fit the stored text; an eleventh does not.
        String line = "<Ustrd>" + "x".repeat(140) + "</Ustrd>";
        Pain001Parser.parse(sample().replace("<Ustrd>Invoice 1001</Ustrd>", line.repeat(10)).getBytes(StandardCharsets.UTF_8));
        assertTrue(reject(sample().replace("<Ustrd>Invoice 1001</Ustrd>", line.repeat(11))).getMessage().contains("too long"));
    }

    @Test
    void futureDatedExecutionIsKeptOnThePayment() throws Exception {
        var message = Pain001Parser.parse(sample().replace("<Dt>2026-11-20</Dt>", "<Dt>2099-06-01</Dt>")
                .getBytes(StandardCharsets.UTF_8));
        assertEquals(java.time.LocalDate.parse("2099-06-01"), message.latestExecutionDate());
        assertEquals(java.time.LocalDate.parse("2099-06-01"), message.transactions().get(0).requestedExecution());
        assertEquals(java.time.LocalDate.parse("2099-06-01"), message.transactions().get(1).requestedExecution());
    }

    @Test
    void rejectsWrongNamespaceAndRootElement() throws Exception {
        reject(sample().replace("pain.001.001.09", "pain.001.001.03"));
        reject(sample().replace("<Document ", "<Other ").replace("</Document>", "</Other>"));
    }

    @Test
    void rejectsNonAudAndFractionalCents() throws Exception {
        reject(sample().replace("<InstdAmt Ccy=\"AUD\">25.50", "<InstdAmt Ccy=\"USD\">25.50"));
        reject(sample().replace(">25.50</InstdAmt>", ">25.505</InstdAmt>"));
        reject(sample().replace(">25.50</InstdAmt>", ">0.00</InstdAmt>"));
        reject(sample().replace(">25.50</InstdAmt>", ">-1.00</InstdAmt>"));
        reject(sample().replace(">25.50</InstdAmt>", ">1e3</InstdAmt>"));
        reject(sample().replace(">25.50</InstdAmt>", ">99999999999999.00</InstdAmt>"));
    }

    @Test
    void rejectsInconsistentControlTotals() throws Exception {
        reject(sample().replaceFirst("<NbOfTxs>2</NbOfTxs>", "<NbOfTxs>3</NbOfTxs>"));
        reject(sample().replaceFirst("<CtrlSum>125.50</CtrlSum>", "<CtrlSum>125.51</CtrlSum>"));
    }

    @Test
    void rejectsBadCreditorAccounts() throws Exception {
        // agent BSB disagrees with the BSB in the account
        reject(sample().replace("<MmbId>033-001</MmbId>", "<MmbId>033-002</MmbId>"));
        // 7-digit account number does not fit the 12-character clearing destination
        reject(sample().replace("033001-654321", "033001-6543210"));
        reject(sample().replace("<Id>DEST00000001</Id>", "<Id>dest0000001</Id>"));
    }

    @Test
    void rejectsBadDebtorAndMethodAndReferences() throws Exception {
        reject(sample().replace("<Id>10</Id>", "<Id>0</Id>"));
        reject(sample().replace("<Id>10</Id>", "<Id>12345678901234567890</Id>"));
        reject(sample().replace("<PmtMtd>TRF</PmtMtd>", "<PmtMtd>CHK</PmtMtd>"));
        reject(sample().replace("INV-1002", "INV-1001"));
        reject(sample().replace("<EndToEndId>INV-1001", "<EndToEndId>bad id with spaces"));
        reject(sample().replace("<Ccy>AUD</Ccy>", "<Ccy>EUR</Ccy>"));
        reject(sample().replace("<Dt>2026-11-20</Dt>", "<Dt>2026-13-40</Dt>"));
    }

    @Test
    void rejectsMissingStructureAndRepeatedElements() throws Exception {
        reject(sample().replace("<PmtMtd>TRF</PmtMtd>", ""));
        reject(sample().replaceFirst("<MsgId>[^<]*</MsgId>", "<MsgId>A</MsgId><MsgId>B</MsgId>"));
        reject(sample().replaceFirst("(?s)<PmtInf>.*</PmtInf>", ""));
    }

    @Test
    void rejectsMoreTransactionsThanTheLimit() {
        var xml = new StringBuilder("""
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pain.001.001.09"><CstmrCdtTrfInitn><GrpHdr>
                <MsgId>M</MsgId><CreDtTm>2026-11-20T09:15:00</CreDtTm><NbOfTxs>%d</NbOfTxs></GrpHdr><PmtInf>
                <PmtMtd>TRF</PmtMtd><ReqdExctnDt><Dt>2026-11-20</Dt></ReqdExctnDt>
                <DbtrAcct><Id><Othr><Id>1</Id></Othr></Id></DbtrAcct>
                """.formatted(Pain001Parser.MAX_TRANSACTIONS + 1));
        for (int index = 0; index <= Pain001Parser.MAX_TRANSACTIONS; index++) {
            xml.append("<CdtTrfTxInf><PmtId><EndToEndId>E").append(index).append("</EndToEndId></PmtId>")
                    .append("<Amt><InstdAmt Ccy=\"AUD\">1.00</InstdAmt></Amt><CdtrAcct><Id><Othr><Id>DEST00000001</Id>")
                    .append("<SchmeNm><Prtry>CLEARING_DEST</Prtry></SchmeNm></Othr></Id></CdtrAcct></CdtTrfTxInf>");
        }
        xml.append("</PmtInf></CstmrCdtTrfInitn></Document>");
        assertTrue(reject(xml.toString()).getMessage().contains("Too many"));
    }

    @Test
    void rejectsOversizedAndEmptyInput() {
        assertThrows(Iso20022Exception.class, () -> Pain001Parser.parse(new byte[0]));
        assertThrows(Iso20022Exception.class, () -> Pain001Parser.parse(new byte[Pain001Parser.MAX_BYTES + 1]));
    }

    // ---- XXE and entity expansion ----

    @Test
    void doesNotResolveExternalEntitiesAndNeverLeaksFileContent(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.txt");
        Files.writeString(secret, "TOP-SECRET-CONTENT");
        String attack = sample().replace("<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
                "<?xml version=\"1.0\"?><!DOCTYPE Document [<!ENTITY xxe SYSTEM \"" + secret.toUri() + "\">]>")
                .replace("<Ustrd>Invoice 1001</Ustrd>", "<Ustrd>&xxe;</Ustrd>");
        var error = reject(attack);
        assertTrue(error.getMessage().contains("DOCTYPE"), error.getMessage());
        assertFalse(error.getMessage().contains("TOP-SECRET"));
    }

    @Test
    void doesNotFetchExternalDtdsOverTheNetwork() throws Exception {
        var hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/evil.dtd";
            reject(sample().replace("<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
                    "<?xml version=\"1.0\"?><!DOCTYPE Document SYSTEM \"" + url + "\">"));
            reject(sample().replace("<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
                    "<?xml version=\"1.0\"?><!DOCTYPE Document [<!ENTITY % remote SYSTEM \"" + url + "\"> %remote;]>"));
        } finally {
            server.stop(0);
        }
        assertEquals(0, hits.get(), "the parser must not make any network request");
    }

    @Test
    void rejectsEntityExpansionBombs() throws Exception {
        String bomb = sample().replace("<?xml version=\"1.0\" encoding=\"UTF-8\"?>", """
                <?xml version="1.0"?><!DOCTYPE Document [
                <!ENTITY a "aaaaaaaaaa"><!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;">
                <!ENTITY c "&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;"><!ENTITY d "&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;">]>""")
                .replace("<Ustrd>Invoice 1001</Ustrd>", "<Ustrd>&d;</Ustrd>");
        assertTrue(reject(bomb).getMessage().contains("DOCTYPE"));
    }

    @Test
    void doesNotProcessXInclude(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.txt");
        Files.writeString(secret, "TOP-SECRET-CONTENT");
        // xi:include is just an unknown element for a parser with XInclude off; it must not be expanded.
        String xml = sample().replace("<Ustrd>Invoice 1001</Ustrd>",
                "<Ustrd xmlns:xi=\"http://www.w3.org/2001/XInclude\"><xi:include parse=\"text\" href=\"" + secret.toUri() + "\"/></Ustrd>");
        var document = SecureXml.parse(xml.getBytes(StandardCharsets.UTF_8), Pain001Parser.MAX_BYTES);
        assertFalse(document.getDocumentElement().getTextContent().contains("TOP-SECRET"));
        assertEquals(2, Pain001Parser.parse(xml.getBytes(StandardCharsets.UTF_8)).transactions().size());
    }

    @Test
    void reportsTruncatedXmlAsNotWellFormed() throws Exception {
        String truncated = sample().substring(0, sample().length() / 2);
        assertThrows(Iso20022Exception.NotWellFormed.class, () -> Pain001Parser.parse(truncated.getBytes(StandardCharsets.UTF_8)));
    }
}
