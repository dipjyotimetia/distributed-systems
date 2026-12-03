package com.banking.payments.iso20022;

import com.banking.payments.clearing.ClearingRecord;
import com.banking.payments.clearing.SettlementFile;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Camt053Test {
    static final UUID FIRST = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");
    static final UUID SECOND = UUID.fromString("11111111-2222-4333-8444-555555555555");

    static String sample() throws IOException {
        try (var in = Camt053Test.class.getResourceAsStream("/iso20022/camt.053.001.08-sample.xml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Iso20022Exception reject(String xml) {
        return assertThrows(Iso20022Exception.class, () -> Camt053.parse(xml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void readsBookedDebitsAndIgnoresCreditsAndPendingEntries() throws Exception {
        var statement = Camt053.parse(sample().getBytes(StandardCharsets.UTF_8));

        assertEquals(LocalDate.of(2026, 11, 20), statement.businessDate());
        assertEquals(7, statement.sequence());
        assertEquals(List.of(
                new ClearingRecord(ClearingRecord.Kind.SETTLED, FIRST, 2550, "C00000000001"),
                new ClearingRecord(ClearingRecord.Kind.SETTLED, SECOND, 10000, "C00000000002")), statement.settlements());
        assertEquals(2, statement.ignoredEntries());
        assertEquals(12550, statement.toSettlementFile().totalMinor());
    }

    @Test
    void buildAndParseRoundTripASettlementFile() {
        var file = new SettlementFile(LocalDate.of(2026, 11, 20), 42, List.of(
                new ClearingRecord(ClearingRecord.Kind.SETTLED, FIRST, 2550, "C00000000001"),
                new ClearingRecord(ClearingRecord.Kind.SETTLED, SECOND, 1, "C00000000002")));
        byte[] xml = Camt053.build(file, Instant.parse("2026-11-20T06:00:00Z"), "062000-000001");

        var statement = Camt053.parse(xml);
        assertEquals(file, statement.toSettlementFile());
        // Deterministic: a retried export regenerates the same bytes.
        assertTrue(java.util.Arrays.equals(xml, Camt053.build(file, Instant.parse("2026-11-20T06:00:00Z"), "062000-000001")));
    }

    @Test
    void anEmptyDayIsAValidStatement() {
        var file = new SettlementFile(LocalDate.of(2026, 11, 21), 3, List.of());
        var statement = Camt053.parse(Camt053.build(file, Instant.parse("2026-11-21T06:00:00Z"), "062000-000001"));
        assertEquals(List.of(), statement.settlements());
    }

    @Test
    void checksBalancesAndEntryCount() throws Exception {
        reject(sample().replace("<Amt Ccy=\"AUD\">884.50</Amt>", "<Amt Ccy=\"AUD\">884.51</Amt>"));
        reject(sample().replace("<NbOfNtries>4</NbOfNtries>", "<NbOfNtries>5</NbOfNtries>"));
    }

    @Test
    void rejectsStatementsAnOperatorMustLookAt() throws Exception {
        reject(sample().replace("<Cd>CLBD</Cd>", "<Cd>CLAV</Cd>"));
        reject(sample().replace("<AcctSvcrRef>C00000000001</AcctSvcrRef>", "<AcctSvcrRef>bad</AcctSvcrRef>"));
        reject(sample().replace("<EndToEndId>11111111222243338444555555555555</EndToEndId>", "<EndToEndId>NOTAPAYMENT</EndToEndId>"));
        reject(sample().replace("<UETR>0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d</UETR>", "<UETR>11111111-2222-4333-8444-555555555555</UETR>"));
        reject(sample().replaceFirst("<Sts><Cd>BOOK</Cd></Sts>", "<Sts><Cd>BOOK</Cd></Sts><RvslInd>true</RvslInd>"));
        reject(sample().replaceFirst("<Amt Ccy=\"AUD\">25.50</Amt>", "<Amt Ccy=\"USD\">25.50</Amt>"));
        reject(sample().replaceFirst("<CdtDbtInd>DBIT</CdtDbtInd>", "<CdtDbtInd>XXXX</CdtDbtInd>"));
        reject(sample().replaceFirst("<ElctrncSeqNb>7</ElctrncSeqNb>", "<ElctrncSeqNb>0</ElctrncSeqNb>"));
        reject(sample().replace("</Stmt>", "</Stmt>" + "<Stmt><Id>2</Id></Stmt>"));
        reject(sample().replace("camt.053.001.08", "camt.053.001.02"));
    }

    @Test
    void exposesTheStatementAccountAndRequiresAnAudAccount() throws Exception {
        var statement = Camt053.parse(sample().getBytes(StandardCharsets.UTF_8));
        assertEquals("062000-000001", statement.account());
        assertTrue(statement.isForAccount("062000-000001"));
        assertTrue(statement.isForAccount("062000000001"));
        assertTrue(!statement.isForAccount("062000-000002"));

        reject(sample().replace("<Id><Othr><Id>062000-000001</Id></Othr></Id>", ""));
        reject(sample().replaceFirst("<Ccy>AUD</Ccy>", "<Ccy>USD</Ccy>"));
    }

    @Test
    void treatsTruncationAsNotWellFormedButXxeAsInvalid() throws Exception {
        String xml = sample();
        assertThrows(Iso20022Exception.NotWellFormed.class,
                () -> Camt053.parse(xml.substring(0, xml.length() - 40).getBytes(StandardCharsets.UTF_8)));

        var xxe = reject(xml.replace("<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
                "<?xml version=\"1.0\"?><!DOCTYPE Document [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"));
        assertTrue(!(xxe instanceof Iso20022Exception.NotWellFormed), "an XXE attempt is invalid, not 'incomplete'");
    }
}
