package com.banking.payments.clearing;

import com.banking.payments.PaymentTracing;
import com.banking.payments.iso20022.Iso20022Exception;
import com.banking.payments.iso20022.Pacs002;
import com.banking.payments.iso20022.Pacs008;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import jakarta.jms.BytesMessage;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.DeliveryMode;
import jakarta.jms.JMSContext;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.TextMessage;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.function.BiConsumer;

/** Uses separate local MQ transactions for sends and receives. */
public final class MqClearingTransport {
    private static final int INVALID_DELIVERY_LIMIT = 3;
    private static final ZoneId SETTLEMENT_ZONE = ZoneId.of("Australia/Sydney");
    private final ConnectionFactory factory;
    private final String username;
    private final String password;
    private final Format format;
    private final String originatorBsb;
    private final String originatorName;

    /** Wire format of outbound instructions. Receivers accept both, so a rollout can be staged. */
    public enum Format {
        FIXED_WIDTH, PACS008;

        public static Format parse(String value) {
            return switch (value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "", "fixed", "fixed-width", "fixed_width" -> FIXED_WIDTH;
                case "pacs008", "pacs.008" -> PACS008;
                default -> throw new IllegalArgumentException("Unknown clearing message format: " + value);
            };
        }
    }

    public MqClearingTransport(ConnectionFactory factory, String username, String password) {
        this(factory, username, password, Format.FIXED_WIDTH, "000000");
    }

    public MqClearingTransport(ConnectionFactory factory, String username, String password, Format format,
                               String originatorBsb) {
        this(factory, username, password, format, originatorBsb, "");
    }

    public MqClearingTransport(ConnectionFactory factory, String username, String password, Format format,
                               String originatorBsb, String originatorName) {
        this.factory = factory;
        this.username = username;
        this.password = password;
        this.format = format;
        this.originatorBsb = originatorBsb;
        // Checked once here so a bad PAYMENTS_ORIGINATOR_NAME fails startup instead of every outbound instruction.
        this.originatorName = Pacs008.originatorName(originatorName);
    }

    public static MqClearingTransport connect(String address, String username, String password) {
        return connect(address, username, password, Format.FIXED_WIDTH, "000000");
    }

    public static MqClearingTransport connect(String address, String username, String password, Format format,
                                              String originatorBsb) {
        return connect(address, username, password, format, originatorBsb, "");
    }

    public static MqClearingTransport connect(String address, String username, String password, Format format,
                                              String originatorBsb, String originatorName) {
        var factory = new ActiveMQConnectionFactory(address);
        // Kind replaces the broker. Without reconnect, a receive stays blocked on the dead socket
        // and the clearing simulator never publishes settlement.
        factory.setReconnectAttempts(-1);
        factory.setRetryInterval(500);
        factory.setCallTimeout(5_000);
        return new MqClearingTransport(factory, username, password, format, originatorBsb, originatorName);
    }

    public void send(String queue, ClearingRecord record) throws JMSException {
        send(queue, record, null);
    }

    public void send(String queue, ClearingRecord record, LocalDate businessDate) throws JMSException {
        if ((record.kind() == ClearingRecord.Kind.SETTLED) != (businessDate != null)) {
            throw new IllegalArgumentException("Only settlement messages require a clearing business date");
        }
        try (JMSContext context = factory.createContext(username, password, JMSContext.SESSION_TRANSACTED)) {
            Message message;
            if (format == Format.PACS008 && record.kind() == ClearingRecord.Kind.INSTRUCTION) {
                byte[] xml = Pacs008.build(record, Instant.now(), LocalDate.now(SETTLEMENT_ZONE), originatorBsb, originatorName);
                message = context.createTextMessage(new String(xml, StandardCharsets.UTF_8));
                message.setStringProperty("messageFormat", "pacs.008.001.08");
            } else if (format == Format.PACS008) {
                byte[] xml = Pacs002.build(record, Instant.now());
                message = context.createTextMessage(new String(xml, StandardCharsets.UTF_8));
                message.setStringProperty("messageFormat", "pacs.002.001.10");
            } else {
                BytesMessage bytes = context.createBytesMessage();
                bytes.writeBytes(record.encode());
                message = bytes;
            }
            message.setJMSCorrelationID(record.paymentId().toString());
            String parent = PaymentTracing.currentParent();
            if (parent != null) message.setStringProperty("traceparent", parent);
            if (businessDate != null) message.setStringProperty("businessDate", businessDate.toString());
            context.createProducer().setDeliveryMode(DeliveryMode.PERSISTENT).send(context.createQueue(queue), message);
            context.commit();
        }
    }

    public record Metadata(String traceParent, LocalDate businessDate) {}

    public static final class InvalidRecord extends RuntimeException {
        public InvalidRecord(String message) {
            super(message);
        }

        private InvalidRecord(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The handler must finish its database transaction before returning.
     * Only permanent validation failures should throw InvalidRecord.
     */
    public boolean receive(String queue, String backoutQueue, long timeoutMillis,
                           BiConsumer<ClearingRecord, Metadata> handler) throws JMSException {
        if (timeoutMillis <= 0 || queue.equals(backoutQueue)) {
            throw new IllegalArgumentException("Invalid MQ receive configuration");
        }
        try (JMSContext context = factory.createContext(username, password, JMSContext.SESSION_TRANSACTED);
             var consumer = context.createConsumer(context.createQueue(queue))) {
            Message message = consumer.receive(timeoutMillis);
            if (message == null) {
                return false;
            }
            try {
                ClearingRecord record = decode(message);
                handler.accept(record, new Metadata(message.getStringProperty("traceparent"), date(record, message)));
            } catch (InvalidRecord invalid) {
                if (message.getIntProperty("JMSXDeliveryCount") >= INVALID_DELIVERY_LIMIT) {
                    if (message instanceof BytesMessage bytes) bytes.reset();
                    context.createProducer().setDeliveryMode(DeliveryMode.PERSISTENT)
                            .send(context.createQueue(backoutQueue), message);
                    context.commit();
                } else {
                    context.rollback();
                }
                throw invalid;
            } catch (RuntimeException retryable) {
                context.rollback();
                throw retryable;
            }
            context.commit();
            return true;
        }
    }

    private static LocalDate date(ClearingRecord record, Message message) throws JMSException {
        String date = message.getStringProperty("businessDate");
        if (record.kind() != ClearingRecord.Kind.SETTLED) {
            if (date != null) throw new InvalidRecord("Unexpected clearing business date");
            return null;
        }
        if (date == null || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw new InvalidRecord("Missing or invalid clearing business date");
        }
        try {
            return LocalDate.parse(date);
        } catch (DateTimeParseException malformed) {
            throw new InvalidRecord("Malformed clearing business date", malformed);
        }
    }

    private static ClearingRecord decode(Message message) throws JMSException {
        ClearingRecord record = message instanceof TextMessage text ? decodePacs008(text) : decodeFixedWidth(message);
        if (!record.paymentId().toString().equals(message.getJMSCorrelationID())) {
            throw new InvalidRecord("MQ correlation ID does not match clearing record");
        }
        return record;
    }

    private static ClearingRecord decodePacs008(TextMessage message) throws JMSException {
        String text = message.getText();
        if (text == null || text.length() > Pacs008.MAX_BYTES) throw new InvalidRecord("Invalid pacs.008 message size");
        byte[] xml = text.getBytes(StandardCharsets.UTF_8);
        boolean status = "pacs.002.001.10".equals(message.getStringProperty("messageFormat"))
                || text.contains(Pacs002.NAMESPACE);
        try {
            return status ? Pacs002.parse(xml) : Pacs008.parse(xml);
        } catch (Iso20022Exception | IllegalArgumentException invalid) {
            throw new InvalidRecord(status ? "Malformed pacs.002 clearing message" : "Malformed pacs.008 clearing message", invalid);
        }
    }

    private static ClearingRecord decodeFixedWidth(Message message) throws JMSException {
        if (!(message instanceof BytesMessage bytes) || bytes.getBodyLength() != ClearingRecord.LENGTH) {
            throw new InvalidRecord("Invalid MQ clearing message type or length");
        }
        byte[] payload = new byte[ClearingRecord.LENGTH];
        if (bytes.readBytes(payload) != payload.length) {
            throw new InvalidRecord("Truncated MQ clearing record");
        }
        ClearingRecord record;
        try {
            record = ClearingRecord.decode(payload);
        } catch (IllegalArgumentException malformed) {
            throw new InvalidRecord("Malformed MQ clearing record", malformed);
        }
        return record;
    }
}
