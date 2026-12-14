package com.banking.payments.clearing;

import jakarta.jms.BytesMessage;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSConsumer;
import jakarta.jms.JMSContext;
import jakarta.jms.JMSProducer;
import jakarta.jms.Queue;
import jakarta.jms.TextMessage;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Artemis-backed test needs a broker; this one checks the message shapes against a mocked JMS context. */
class MqClearingTransportFormatTest {
    private static final UUID ID = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");
    private final ConnectionFactory factory = mock(ConnectionFactory.class);
    private final JMSContext context = mock(JMSContext.class);
    private final JMSProducer producer = mock(JMSProducer.class);

    MqClearingTransportFormatTest() {
        when(factory.createContext("app", "pw", JMSContext.SESSION_TRANSACTED)).thenReturn(context);
        when(context.createQueue(anyString())).thenReturn(mock(Queue.class));
        when(context.createProducer()).thenReturn(producer);
        when(producer.setDeliveryMode(anyInt())).thenReturn(producer);
    }

    @Test
    void fixedWidthRemainsTheDefaultAndSendsBytes() throws Exception {
        var bytes = mock(BytesMessage.class);
        when(context.createBytesMessage()).thenReturn(bytes);
        var record = new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, ID, 2550, "DEST00000001");

        new MqClearingTransport(factory, "app", "pw").send("REQ", record);

        verify(bytes).writeBytes(record.encode());
        verify(bytes).setJMSCorrelationID(ID.toString());
        verify(context).commit();
    }

    @Test
    void pacs008FormatSendsInstructionsAsPacs008AndRepliesAsPacs002() throws Exception {
        var text = mock(TextMessage.class);
        var sent = new AtomicReference<String>();
        when(context.createTextMessage(any(String.class))).thenAnswer(call -> {
            sent.set(call.getArgument(0));
            return text;
        });
        var bytes = mock(BytesMessage.class);
        when(context.createBytesMessage()).thenReturn(bytes);
        var transport = new MqClearingTransport(factory, "app", "pw", MqClearingTransport.Format.PACS008, "062000", "Test Originator Bank");

        var instruction = new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, ID, 2550, "033001654321");
        transport.send("REQ", instruction);
        assertTrue(sent.get().contains("pacs.008.001.08"));
        String debtorAgent = sent.get().substring(sent.get().indexOf("<DbtrAgt>"), sent.get().indexOf("</DbtrAgt>"));
        assertTrue(debtorAgent.contains("<Nm>Test Originator Bank</Nm>"), debtorAgent);
        assertTrue(sent.get().substring(sent.get().indexOf("<Dbtr>"), sent.get().indexOf("</Dbtr>")).contains("<Nm>NOTPROVIDED</Nm>"));
        assertEquals(instruction, com.banking.payments.iso20022.Pacs008.parse(sent.get().getBytes(StandardCharsets.UTF_8)));
        verify(text).setStringProperty("messageFormat", "pacs.008.001.08");
        verify(text).setJMSCorrelationID(ID.toString());

        var accepted = new ClearingRecord(ClearingRecord.Kind.ACCEPTED, ID, 2550, "C00000000001");
        transport.send("REPLY", accepted);
        assertTrue(sent.get().contains("pacs.002.001.10"));
        assertEquals(accepted, com.banking.payments.iso20022.Pacs002.parse(sent.get().getBytes(StandardCharsets.UTF_8)));
        verify(text).setStringProperty("messageFormat", "pacs.002.001.10");
    }

    @Test
    void receiveAcceptsBothFormatsAndChecksTheCorrelationId() throws Exception {
        var consumer = mock(JMSConsumer.class);
        when(context.createConsumer(any(Queue.class))).thenReturn(consumer);
        var record = new ClearingRecord(ClearingRecord.Kind.INSTRUCTION, ID, 2550, "033001654321");
        var xml = new String(com.banking.payments.iso20022.Pacs008.build(record, java.time.Instant.now(),
                java.time.LocalDate.of(2026, 11, 20), "062000", "Test Originator Bank"), StandardCharsets.UTF_8);
        var transport = new MqClearingTransport(factory, "app", "pw");

        TextMessage pacs = mock(TextMessage.class);
        when(pacs.getText()).thenReturn(xml);
        when(pacs.getJMSCorrelationID()).thenReturn(ID.toString());
        when(consumer.receive(100)).thenReturn(pacs);
        var received = new AtomicReference<ClearingRecord>();
        assertTrue(transport.receive("REQ", "BACKOUT", 100, (actual, metadata) -> received.set(actual)));
        assertEquals(record, received.get());

        BytesMessage fixed = mock(BytesMessage.class);
        byte[] encoded = record.encode();
        when(fixed.getBodyLength()).thenReturn((long) encoded.length);
        when(fixed.readBytes(any(byte[].class))).thenAnswer(call -> {
            System.arraycopy(encoded, 0, call.<byte[]>getArgument(0), 0, encoded.length);
            return encoded.length;
        });
        when(fixed.getJMSCorrelationID()).thenReturn(ID.toString());
        when(consumer.receive(100)).thenReturn(fixed);
        received.set(null);
        assertTrue(transport.receive("REQ", "BACKOUT", 100, (actual, metadata) -> received.set(actual)));
        assertEquals(record, received.get());

        var accepted = new ClearingRecord(ClearingRecord.Kind.ACCEPTED, ID, 2550, "C00000000001");
        TextMessage status = mock(TextMessage.class);
        when(status.getText()).thenReturn(new String(com.banking.payments.iso20022.Pacs002.build(accepted, java.time.Instant.parse("2026-11-20T01:15:00Z")), StandardCharsets.UTF_8));
        when(status.getJMSCorrelationID()).thenReturn(ID.toString());
        when(consumer.receive(100)).thenReturn(status);
        received.set(null);
        assertTrue(transport.receive("REPLY", "BACKOUT", 100, (actual, metadata) -> received.set(actual)));
        assertEquals(accepted, received.get());

        TextMessage wrongCorrelation = mock(TextMessage.class);
        when(wrongCorrelation.getText()).thenReturn(xml);
        when(wrongCorrelation.getJMSCorrelationID()).thenReturn(UUID.randomUUID().toString());
        when(wrongCorrelation.getIntProperty("JMSXDeliveryCount")).thenReturn(1);
        when(consumer.receive(100)).thenReturn(wrongCorrelation);
        assertThrows(MqClearingTransport.InvalidRecord.class,
                () -> transport.receive("REQ", "BACKOUT", 100, (actual, metadata) -> { }));
        verify(context).rollback();
    }

    @Test
    void receiveTreatsMalformedPacs008AsInvalidAndXxeAsInvalid() throws Exception {
        var consumer = mock(JMSConsumer.class);
        when(context.createConsumer(any(Queue.class))).thenReturn(consumer);
        var transport = new MqClearingTransport(factory, "app", "pw");
        for (String body : new String[] {"<not-xml", "<?xml version=\"1.0\"?><!DOCTYPE Document [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><Document/>"}) {
            TextMessage message = mock(TextMessage.class);
            when(message.getText()).thenReturn(body);
            when(message.getJMSCorrelationID()).thenReturn(ID.toString());
            when(message.getIntProperty("JMSXDeliveryCount")).thenReturn(1);
            when(consumer.receive(100)).thenReturn(message);
            assertThrows(MqClearingTransport.InvalidRecord.class,
                    () -> transport.receive("REQ", "BACKOUT", 100, (actual, metadata) -> { }));
        }
    }

    @Test
    void refusesAnInvalidOriginatorNameWhenTheTransportIsBuilt() {
        assertThrows(IllegalArgumentException.class, () -> new MqClearingTransport(factory, "app", "pw",
                MqClearingTransport.Format.PACS008, "062000", "Test\nOriginator Bank"));
        assertThrows(IllegalArgumentException.class, () -> new MqClearingTransport(factory, "app", "pw",
                MqClearingTransport.Format.PACS008, "062000", "N".repeat(141)));
        // Checked whatever the format, so the worker fails at startup rather than when it switches to pacs.008.
        assertThrows(IllegalArgumentException.class, () -> new MqClearingTransport(factory, "app", "pw",
                MqClearingTransport.Format.FIXED_WIDTH, "062000", "Test\u0000Bank"));
    }

    @Test
    void parsesFormatNames() {
        assertEquals(MqClearingTransport.Format.FIXED_WIDTH, MqClearingTransport.Format.parse(""));
        assertEquals(MqClearingTransport.Format.FIXED_WIDTH, MqClearingTransport.Format.parse("fixed"));
        assertEquals(MqClearingTransport.Format.PACS008, MqClearingTransport.Format.parse("PACS008"));
        assertThrows(IllegalArgumentException.class, () -> MqClearingTransport.Format.parse("swift"));
    }
}
