package com.banking.transactionsservice.event;

import com.banking.events.TransactionEvent;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumWriter;
import org.apache.avro.util.ClassSecurityValidator;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class SchemaRegistryAvroEncoderTest {

    @Test
    void trustsGeneratedEventClassesForAvroSerialize() throws Exception {
        SchemaRegistryAvroEncoder.trustGeneratedEventClasses();
        assertDoesNotThrow(() -> ClassSecurityValidator.validate(TransactionEvent.class));

        TransactionEvent event = TransactionEvent.newBuilder()
                .setTransactionId(1L)
                .setAccountId(2L)
                .setUserId(3L)
                .setAmount(1.25)
                .setTransactionType("DEPOSIT")
                .setStatus("COMPLETED")
                .setTimestamp("2026-11-22T00:00:00Z")
                .build();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        var encoder = EncoderFactory.get().binaryEncoder(out, null);
        new SpecificDatumWriter<TransactionEvent>(event.getSchema()).write(event, encoder);
        encoder.flush();
        assertTrue(out.size() > 0);
    }

    @Test
    void jsonModePassesThroughUtf8Bytes() throws Exception {
        SchemaRegistryAvroEncoder encoder = new SchemaRegistryAvroEncoder("", "json");
        byte[] value = encoder.encode("transaction-events", "{\"transaction_id\":1}");
        assertEquals("{\"transaction_id\":1}", new String(value, StandardCharsets.UTF_8));
        assertFalse(encoder.enabled());
    }

    @Test
    void confluentWirePrefixesMagicAndSchemaId() {
        byte[] payload = SchemaRegistryAvroEncoder.confluentWire(99, new byte[]{1, 2, 3});
        assertEquals(0, payload[0]);
        assertEquals(99, ByteBuffer.wrap(payload, 1, 4).getInt());
        assertArrayEquals(new byte[]{1, 2, 3}, Arrays.copyOfRange(payload, 5, payload.length));
    }

    @Test
    void movementTopicPassesThroughWhenRegistryMissing() throws Exception {
        SchemaRegistryAvroEncoder encoder = new SchemaRegistryAvroEncoder("", "avro");
        String json = "{\"schemaVersion\":1,\"eventId\":\"e1\",\"movementId\":\"m1\",\"type\":\"DEPOSIT\","
                + "\"money\":{\"currency\":\"AUD\",\"amount\":\"1.00\"},\"status\":\"PENDING\","
                + "\"occurredAt\":\"2026-11-21T01:00:01Z\"}";
        byte[] value = encoder.encode("movement-lifecycle-v1", json);
        assertEquals(json, new String(value, StandardCharsets.UTF_8));
        assertFalse(encoder.enabled());
    }

    @Test
    void avroIsEnabledByDefaultWhenRegistryConfigured() {
        assertTrue(new SchemaRegistryAvroEncoder("http://banking-kafka:8081", "avro").enabled());
    }

    /** A registry that hands out schema id 7 for any subject, so the Avro path can be exercised offline. */
    private static com.sun.net.httpserver.HttpServer registry() throws java.io.IOException {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "{\"id\":7}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static TransactionEvent decode(byte[] wire) throws Exception {
        assertEquals(0, wire[0]);
        assertEquals(7, ByteBuffer.wrap(wire, 1, 4).getInt());
        var decoder = org.apache.avro.io.DecoderFactory.get().binaryDecoder(wire, 5, wire.length - 5, null);
        return new org.apache.avro.specific.SpecificDatumReader<>(TransactionEvent.class).read(null, decoder);
    }

    @Test
    void aCrossCurrencyTransferEventCarriesBothLegs() throws Exception {
        SchemaRegistryAvroEncoder.trustGeneratedEventClasses();
        var server = registry();
        try {
            var encoder = new SchemaRegistryAvroEncoder("http://127.0.0.1:" + server.getAddress().getPort(), "avro");
            String json = "{\"transaction_id\":5,\"account_id\":61,\"user_id\":3,\"amount\":100.00,"
                    + "\"transaction_type\":\"TRANSFER\",\"status\":\"COMPLETED\",\"timestamp\":\"2026-12-01T00:00:00Z\","
                    + "\"currency\":\"AUD\",\"credit_amount\":\"9801\",\"credit_currency\":\"JPY\","
                    + "\"fx_rate\":\"98.01000000\",\"fx_quote_id\":\"6f1c0c9e-5a35-4cde-9f0e-0c7f4c1d6a11\"}";
            TransactionEvent event = decode(encoder.encode("transaction-events", json));
            assertEquals("AUD", event.getCurrency().toString());
            assertEquals("9801", event.getCreditAmount().toString());
            assertEquals("JPY", event.getCreditCurrency().toString());
            assertEquals("98.01000000", event.getFxRate().toString());
            assertEquals("6f1c0c9e-5a35-4cde-9f0e-0c7f4c1d6a11", event.getFxQuoteId().toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aSameCurrencyEventLeavesTheFxFieldsNull() throws Exception {
        SchemaRegistryAvroEncoder.trustGeneratedEventClasses();
        var server = registry();
        try {
            var encoder = new SchemaRegistryAvroEncoder("http://127.0.0.1:" + server.getAddress().getPort(), "avro");
            TransactionEvent event = decode(encoder.encode("transaction-events",
                    "{\"transaction_id\":5,\"account_id\":61,\"user_id\":3,\"amount\":10.5,"
                            + "\"transaction_type\":\"DEPOSIT\",\"status\":\"COMPLETED\",\"timestamp\":\"2026-12-01T00:00:00Z\"}"));
            assertNull(event.getCurrency());
            assertNull(event.getCreditAmount());
            assertNull(event.getFxQuoteId());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theNewSchemaCanReadEventsWrittenWithTheOldOne() {
        var previous = new org.apache.avro.Schema.Parser().parse("""
                {"type":"record","name":"TransactionEvent","namespace":"com.banking.events","fields":[
                 {"name":"transaction_id","type":"long"},{"name":"account_id","type":["null","long"],"default":null},
                 {"name":"user_id","type":"long"},{"name":"amount","type":"double"},
                 {"name":"transaction_type","type":"string"},{"name":"status","type":"string"},
                 {"name":"timestamp","type":"string"}]}""");
        var result = org.apache.avro.SchemaCompatibility.checkReaderWriterCompatibility(
                TransactionEvent.getClassSchema(), previous);
        assertEquals(org.apache.avro.SchemaCompatibility.SchemaCompatibilityType.COMPATIBLE,
                result.getType(), result.getDescription());
    }

    private static final String DEPOSIT = "{\"transaction_id\":5,\"account_id\":61,\"user_id\":3,\"amount\":10.5,"
            + "\"transaction_type\":\"DEPOSIT\",\"status\":\"COMPLETED\",\"timestamp\":\"2026-12-01T00:00:00Z\"}";

    @Test
    void aRegistryServerErrorIsTransient() throws Exception {
        SchemaRegistryAvroEncoder.trustGeneratedEventClasses();
        var server = answering(503);
        try {
            var encoder = new SchemaRegistryAvroEncoder("http://127.0.0.1:" + server.getAddress().getPort(), "avro");
            var failure = assertThrows(SchemaRegistryAvroEncoder.RegistryUnavailableException.class,
                    () -> encoder.encode("transaction-events", DEPOSIT));
            assertTrue(TransactionEventOutbox.isTransient(failure));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anIncompatibleSchemaIsDeterministic() throws Exception {
        SchemaRegistryAvroEncoder.trustGeneratedEventClasses();
        for (int status : new int[]{409, 422}) {
            var server = answering(status);
            try {
                var encoder = new SchemaRegistryAvroEncoder("http://127.0.0.1:" + server.getAddress().getPort(), "avro");
                var failure = assertThrows(SchemaRegistryAvroEncoder.SchemaRejectedException.class,
                        () -> encoder.encode("transaction-events", DEPOSIT));
                assertFalse(TransactionEventOutbox.isTransient(failure), "HTTP " + status);
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void anUnreachableRegistryIsTransient() throws Exception {
        SchemaRegistryAvroEncoder.trustGeneratedEventClasses();
        int port;
        try (var socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        var encoder = new SchemaRegistryAvroEncoder("http://127.0.0.1:" + port, "avro");
        var failure = assertThrows(SchemaRegistryAvroEncoder.RegistryUnavailableException.class,
                () -> encoder.encode("transaction-events", DEPOSIT));
        assertTrue(TransactionEventOutbox.isTransient(failure));
    }

    @Test
    void anUnparseablePayloadIsDeterministic() {
        var encoder = new SchemaRegistryAvroEncoder("http://127.0.0.1:1", "avro");
        var failure = assertThrows(RuntimeException.class, () -> encoder.encode("transaction-events", "{not json"));
        assertFalse(TransactionEventOutbox.isTransient(failure));
    }

    private static com.sun.net.httpserver.HttpServer answering(int status) throws java.io.IOException {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "{\"error_code\":1}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }
}
