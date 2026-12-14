package com.banking.payments.iso20022;

import com.banking.payments.clearing.ClearingRecord;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Pacs002Test {
    private static final UUID ID = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");
    private static final Instant NOW = Instant.parse("2026-11-20T01:15:00Z");

    @Test
    void roundTripsAcceptedSettledAndRejected() {
        for (ClearingRecord.Kind kind : new ClearingRecord.Kind[] {
                ClearingRecord.Kind.ACCEPTED, ClearingRecord.Kind.SETTLED, ClearingRecord.Kind.REJECTED}) {
            var reply = new ClearingRecord(kind, ID, 2550, "C00000000001");
            byte[] xml = Pacs002.build(reply, NOW);
            String text = new String(xml, StandardCharsets.UTF_8);
            assertTrue(text.contains(Pacs002.NAMESPACE));
            if (kind == ClearingRecord.Kind.REJECTED) assertTrue(text.contains("MS03"));
            assertEquals(reply, Pacs002.parse(xml));
        }
    }

    @Test
    void givesEachStatusReportItsOwnMessageId() {
        String accepted = new String(Pacs002.build(new ClearingRecord(ClearingRecord.Kind.ACCEPTED, ID, 2550, "C00000000001"), NOW),
                StandardCharsets.UTF_8);
        String settled = new String(Pacs002.build(new ClearingRecord(ClearingRecord.Kind.SETTLED, ID, 2550, "C00000000001"), NOW),
                StandardCharsets.UTF_8);
        String first = messageId(accepted);
        String second = messageId(settled);
        assertNotEquals(first, second);
        assertNotEquals(PaymentRefs.endToEndId(ID), first);
        assertTrue(first.length() <= 35, first);
    }

    private static String messageId(String xml) {
        var matcher = java.util.regex.Pattern.compile("<MsgId>([^<]+)</MsgId>").matcher(xml);
        assertTrue(matcher.find(), xml);
        return matcher.group(1);
    }

    @Test
    void refusesAnInstructionAndARejectionWithoutAReason() {
        var instruction = new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, ID, 2550, "DEST00000001");
        assertThrows(IllegalArgumentException.class, () -> Pacs002.build(instruction, NOW));
        byte[] rejected = Pacs002.build(new ClearingRecord(ClearingRecord.Kind.REJECTED, ID, 2550, "C00000000001"), NOW);
        String stripped = new String(rejected, StandardCharsets.UTF_8).replaceAll("(?s)<StsRsnInf>.*</StsRsnInf>", "");
        assertThrows(Iso20022Exception.class, () -> Pacs002.parse(stripped.getBytes(StandardCharsets.UTF_8)));
    }
}
