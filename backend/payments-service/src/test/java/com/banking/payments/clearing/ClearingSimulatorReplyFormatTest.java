package com.banking.payments.clearing;

import com.banking.payments.PaymentTracing;
import com.banking.payments.iso20022.Pacs002;
import com.banking.payments.settlement.BusinessDay;
import io.opentelemetry.api.OpenTelemetry;
import jakarta.jms.BytesMessage;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSConsumer;
import jakarta.jms.JMSContext;
import jakarta.jms.JMSProducer;
import jakarta.jms.Queue;
import jakarta.jms.TextMessage;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Drives one simulator poll against a mocked JMS context and a mocked clearing database. */
class ClearingSimulatorReplyFormatTest {
    private static final UUID ID = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");
    private final ConnectionFactory factory = mock(ConnectionFactory.class);
    private final JMSContext context = mock(JMSContext.class);
    private final JMSProducer producer = mock(JMSProducer.class);
    private final JMSConsumer consumer = mock(JMSConsumer.class);
    private final TextMessage text = mock(TextMessage.class);
    private final BytesMessage bytes = mock(BytesMessage.class);
    private final AtomicReference<String> sentText = new AtomicReference<>();
    private final JdbcTemplate db = mock(JdbcTemplate.class);

    @SuppressWarnings("unchecked")
    ClearingSimulatorReplyFormatTest() throws Exception {
        when(factory.createContext("app", "pw", JMSContext.SESSION_TRANSACTED)).thenReturn(context);
        when(context.createQueue(anyString())).thenReturn(mock(Queue.class));
        when(context.createProducer()).thenReturn(producer);
        when(producer.setDeliveryMode(anyInt())).thenReturn(producer);
        // No new instruction on the request queue: the poll only publishes the due reply.
        when(context.createConsumer(any(Queue.class))).thenReturn(consumer);
        when(consumer.receive(anyLong())).thenReturn(null);
        when(context.createTextMessage(any(String.class))).thenAnswer(call -> {
            sentText.set(call.getArgument(0));
            return text;
        });
        when(context.createBytesMessage()).thenReturn(bytes);

        // One ACCEPTED reply is due for the payment.
        ResultSet row = mock(ResultSet.class);
        when(row.getString("kind")).thenReturn("ACCEPTED");
        when(row.getObject("payment_id", UUID.class)).thenReturn(ID);
        when(row.getLong("amount_minor")).thenReturn(2550L);
        when(row.getString("reference")).thenReturn("C00000000001");
        when(row.getObject("due_at", OffsetDateTime.class)).thenReturn(OffsetDateTime.now());
        when(db.query(anyString(), any(RowMapper.class)))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));
    }

    private ClearingSimulator simulator(MqClearingTransport.Format format) {
        var transport = new MqClearingTransport(factory, "app", "pw", format, "000000");
        return new ClearingSimulator(db, new TransactionTemplate(mock(PlatformTransactionManager.class)),
                new PaymentTracing(OpenTelemetry.noop()),
                new BusinessDay(ZoneId.of("Australia/Sydney"), LocalTime.of(17, 0)),
                transport, "REQ", "REPLY", "BACKOUT", Duration.ofSeconds(10));
    }

    @Test
    void repliesAsPacs002WhenTheClearingFormatIsPacs008() throws Exception {
        simulator(MqClearingTransport.Format.parse("pacs008")).poll();

        assertNotNull(sentText.get(), "the simulator did not send a text reply");
        assertTrue(sentText.get().contains(Pacs002.NAMESPACE), sentText.get());
        assertEquals(new ClearingRecord(ClearingRecord.Kind.ACCEPTED, ID, 2550, "C00000000001"),
                Pacs002.parse(sentText.get().getBytes(StandardCharsets.UTF_8)));
        verify(text).setStringProperty("messageFormat", "pacs.002.001.10");
        verify(text).setJMSCorrelationID(ID.toString());
        verify(context, never()).createBytesMessage();
        verify(db).update(anyString(), eq(ID), eq("ACCEPTED"));
    }

    @Test
    void keepsFixedWidthRepliesByDefault() throws Exception {
        simulator(MqClearingTransport.Format.parse("fixed")).poll();

        assertNull(sentText.get(), "a fixed-width simulator sent an XML reply");
        verify(bytes).writeBytes(new ClearingRecord(ClearingRecord.Kind.ACCEPTED, ID, 2550, "C00000000001").encode());
        verify(db).update(anyString(), eq(ID), eq("ACCEPTED"));
    }
}
