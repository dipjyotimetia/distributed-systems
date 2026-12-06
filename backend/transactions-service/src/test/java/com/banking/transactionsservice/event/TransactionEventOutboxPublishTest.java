package com.banking.transactionsservice.event;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TransactionEventOutboxPublishTest {

    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private PlatformTransactionManager manager;
    @Mock
    private KafkaTemplate<String, byte[]> kafka;
    @Mock
    private SchemaRegistryAvroEncoder encoder;

    private SimpleMeterRegistry metrics;
    private TransactionEventOutbox outbox;

    @BeforeEach
    void setUp() {
        metrics = new SimpleMeterRegistry();
        lenient().when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        outbox = new TransactionEventOutbox(jdbc, manager, kafka, encoder, metrics,
                "transaction-events", true, 5, 14, 30, 1000, 60000);
        lenient().when(jdbc.queryForObject(contains("pg_try_advisory_xact_lock"), eq(Boolean.class), any()))
                .thenReturn(true);
        lenient().when(encoder.encode(anyString(), anyString())).thenAnswer(invocation ->
                invocation.getArgument(1, String.class).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void publishContinuesTheStoredTraceWithAProducerSpan() throws Exception {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(spans)).build();
        outbox.setOpenTelemetry(OpenTelemetrySdk.builder().setTracerProvider(provider).build());
        stubOldestAge(0.0);
        stubClaimSequence(row(12L, "98", null, null, "{\"transaction_id\":98}",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", 0));
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        outbox.publishPending();

        ArgumentCaptor<ProducerRecord<String, byte[]>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafka).send(captor.capture());
        SpanData span = spans.getFinishedSpanItems().get(0);
        assertEquals(SpanKind.PRODUCER, span.getKind());
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", span.getTraceId());
        assertEquals("00f067aa0ba902b7", span.getParentSpanId());
        assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-" + span.getSpanId() + "-01",
                new String(captor.getValue().headers().lastHeader("traceparent").value(), StandardCharsets.US_ASCII));
        assertEquals(1, captor.getValue().headers().toArray().length);
        provider.close();
    }

    @Test
    void publishPendingMarksRowAfterSuccessfulSend() throws Exception {
        stubOldestAge(0.0);
        stubClaimSequence(row(11L, "99", null, null, "{\"transaction_id\":99}",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", 0));
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        outbox.publishPending();

        verify(encoder).encode("transaction-events", "{\"transaction_id\":99}");
        ArgumentCaptor<ProducerRecord<String, byte[]>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafka).send(captor.capture());
        ProducerRecord<String, byte[]> record = captor.getValue();
        assertEquals("transaction-events", record.topic());
        assertEquals("99", record.key());
        assertNotNull(record.headers().lastHeader("traceparent"));
        assertEquals("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                new String(record.headers().lastHeader("traceparent").value(), StandardCharsets.US_ASCII));
        verify(jdbc).update(contains("published_at = CURRENT_TIMESTAMP"), eq(11L), eq("token-11"));
        verify(jdbc, atLeastOnce()).query(contains("FOR UPDATE OF e SKIP LOCKED"), any(RowMapper.class), eq(30), any());
        verify(jdbc, atLeastOnce()).query(contains("claimed_until = clock_timestamp()"), any(RowMapper.class), eq(30), any());
    }

    @Test
    void transientFailureBacksOffWithoutCountingAnAttempt() throws Exception {
        stubOldestAge(1.0);
        // Already four counted attempts: a transient failure must not push it into quarantine.
        stubClaimSequence(row(1L, "10", null, null, "{\"transaction_id\":10}", null, 4, 2),
                row(2L, "20", null, null, "{\"transaction_id\":20}", null, 0, 0));
        // (row 2 would be next if the batch did not stop)
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new TimeoutException("broker unreachable")));

        outbox.publishPending();

        // The batch stops at the backing-off row; the row behind it is not even claimed.
        verify(jdbc, times(1)).query(contains("FOR UPDATE OF e SKIP LOCKED"), any(RowMapper.class), any(), any());
        verify(kafka, times(1)).send(any(ProducerRecord.class));
        verify(jdbc).update(contains("transient_failures = ?"), eq(3), contains("TimeoutException"), eq(4000L),
                eq(1L), eq("token-1"));
        verify(jdbc, never()).update(contains("publish_attempts = ?"), any(), any(), any(), any(), any());
        verify(jdbc, never()).update(contains("published_at = CURRENT_TIMESTAMP"), any(), any());
        verify(jdbc, never()).update(contains("failed_at = CURRENT_TIMESTAMP"), any(), any(), any(), any());
        assertEquals(0.0, metrics.counter("transactions.outbox.quarantined").count());
        assertEquals(1.0, metrics.counter("transactions.outbox.transient.failures").count());
    }

    @Test
    void brokerUnavailableIsTransient() throws Exception {
        stubOldestAge(1.0);
        stubClaimSequence(row(1L, "10", null, null, "{\"transaction_id\":10}", null, 4, 0));
        when(kafka.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.failedFuture(
                new org.apache.kafka.common.errors.NotEnoughReplicasException("isr")));

        outbox.publishPending();

        verify(jdbc).update(contains("transient_failures = ?"), eq(1), anyString(), eq(1000L), eq(1L), eq("token-1"));
        verify(jdbc, never()).update(contains("failed_at = CURRENT_TIMESTAMP"), any(), any(), any(), any());
    }

    @Test
    void deterministicFailureBelowMaxCountsAndBacksOff() throws Exception {
        stubOldestAge(1.0);
        stubClaimSequence(row(1L, "10", null, null, "{\"transaction_id\":10}", null, 1, 0));
        when(kafka.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.failedFuture(
                new org.apache.kafka.common.errors.RecordTooLargeException("too big")));

        outbox.publishPending();

        verify(kafka, times(1)).send(any(ProducerRecord.class));
        verify(jdbc).update(contains("publish_attempts = ?"), eq(2), contains("RecordTooLargeException"), eq(2000L),
                eq(1L), eq("token-1"));
        verify(jdbc, never()).update(contains("failed_at = CURRENT_TIMESTAMP"), any(), any(), any(), any());
    }

    @Test
    void encodingFailureIsDeterministic() throws Exception {
        stubOldestAge(0.0);
        stubClaimSequence(row(1L, "10", null, null, "{bad", null, 4, 0));
        when(encoder.encode(anyString(), eq("{bad"))).thenThrow(new IllegalStateException("Avro encode failed",
                new com.fasterxml.jackson.core.JsonParseException(null, "bad json")));
        when(jdbc.update(contains("failed_at = CURRENT_TIMESTAMP"), any(), any(), any(), any())).thenReturn(1);

        outbox.publishPending();

        verify(kafka, never()).send(any(ProducerRecord.class));
        verify(jdbc).update(contains("failed_at = CURRENT_TIMESTAMP"), eq(5), anyString(), eq(1L), eq("token-1"));
        assertEquals(1.0, metrics.counter("transactions.outbox.quarantined").count());
    }

    @Test
    void publishPendingQuarantinesAndContinuesAfterMaxAttempts() throws Exception {
        stubOldestAge(0.0);
        stubClaimSequence(
                row(1L, "10", null, null, "{\"transaction_id\":10}", null, 4, 0),
                row(2L, "20", null, null, "{\"transaction_id\":20}", null, 0, 0));
        when(jdbc.update(contains("failed_at = CURRENT_TIMESTAMP"), any(), any(), any(), any())).thenReturn(1);
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new org.apache.kafka.common.errors.RecordTooLargeException("poison")))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        outbox.publishPending();

        verify(kafka, times(2)).send(any(ProducerRecord.class));
        verify(jdbc).update(contains("failed_at = CURRENT_TIMESTAMP"), eq(5), contains("RecordTooLargeException"), eq(1L), eq("token-1"));
        verify(jdbc).update(contains("published_at = CURRENT_TIMESTAMP"), eq(2L), eq("token-2"));
        assertEquals(1.0, metrics.counter("transactions.outbox.quarantined").count());
    }

    @Test
    void lostLeaseDuringQuarantineStopsTheBatchWithoutCounting() throws Exception {
        stubOldestAge(0.0);
        stubClaimSequence(row(1L, "10", null, null, "{\"transaction_id\":10}", null, 4, 0));
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new org.apache.kafka.common.errors.RecordTooLargeException("poison")));

        outbox.publishPending();

        verify(kafka, times(1)).send(any(ProducerRecord.class));
        assertEquals(0.0, metrics.counter("transactions.outbox.quarantined").count());
    }

    @Test
    void backoffDoublesUpToTheCap() {
        assertEquals(1000L, outbox.backoffMs(1));
        assertEquals(2000L, outbox.backoffMs(2));
        assertEquals(32000L, outbox.backoffMs(6));
        assertEquals(60000L, outbox.backoffMs(7));
        assertEquals(60000L, outbox.backoffMs(500));
    }

    @Test
    void publishPendingClaimsNothingWhileAnotherRelayIsClaiming() {
        stubOldestAge(0.0);
        when(jdbc.queryForObject(contains("pg_try_advisory_xact_lock"), eq(Boolean.class), any()))
                .thenReturn(false);

        outbox.publishPending();

        verify(jdbc, never()).query(contains("FOR UPDATE OF e SKIP LOCKED"), any(RowMapper.class), any(), any());
        verify(kafka, never()).send(any(ProducerRecord.class));
    }

    @Test
    void publishPendingUsesMovementTopicAndKey() throws Exception {
        stubOldestAge(0.0);
        stubClaimSequence(row(7L, null, "mov-1", "movement-lifecycle-v1", "{\"eventId\":\"e1\"}", null, 0));
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        outbox.publishPending();

        verify(encoder).encode("movement-lifecycle-v1", "{\"eventId\":\"e1\"}");
        ArgumentCaptor<ProducerRecord<String, byte[]>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafka).send(captor.capture());
        assertEquals("movement-lifecycle-v1", captor.getValue().topic());
        assertEquals("mov-1", captor.getValue().key());
        verify(jdbc).update(contains("published_at = CURRENT_TIMESTAMP"), eq(7L), eq("token-7"));
    }

    @Test
    void cleanupPublishedDeletesPublishedAndQuarantinedRows() {
        when(jdbc.update(contains("DELETE FROM transactions_service.event_outbox"), eq(14), eq(14)))
                .thenReturn(3);

        outbox.cleanupPublished();

        verify(jdbc).update(argThat((String sql) ->
                        sql.contains("published_at IS NOT NULL") && sql.contains("failed_at IS NOT NULL")),
                eq(14), eq(14));
    }

    @Test
    void cleanupPublishedRunsWhenPublishDisabled() {
        TransactionEventOutbox disabled = new TransactionEventOutbox(jdbc, manager, kafka, encoder, metrics,
                "transaction-events", false, 5, 14, 30, 1000, 60000);
        when(jdbc.update(contains("DELETE FROM transactions_service.event_outbox"), eq(14), eq(14)))
                .thenReturn(1);

        disabled.cleanupPublished();

        verify(jdbc).update(contains("DELETE FROM transactions_service.event_outbox"), eq(14), eq(14));
        verify(kafka, never()).send(any(ProducerRecord.class));
    }

    private void stubOldestAge(double seconds) {
        when(jdbc.queryForObject(contains("MIN(created_at)"), eq(Double.class))).thenReturn(seconds);
    }

    @SuppressWarnings("unchecked")
    private void stubClaimSequence(ResultSet... rows) throws Exception {
        AtomicInteger index = new AtomicInteger();
        when(jdbc.query(contains("FOR UPDATE OF e SKIP LOCKED"), any(RowMapper.class), any(), any())).thenAnswer(invocation -> {
            RowMapper<Object> mapper = invocation.getArgument(1);
            int i = index.getAndIncrement();
            if (i >= rows.length) {
                return List.of();
            }
            return List.of(mapper.mapRow(rows[i], 0));
        });
    }

    private static ResultSet row(long id, String transactionId, String movementId, String topic, String payload,
                                 String traceParent, int publishAttempts) throws Exception {
        return row(id, transactionId, movementId, topic, payload, traceParent, publishAttempts, 0);
    }

    private static ResultSet row(long id, String transactionId, String movementId, String topic, String payload,
                                 String traceParent, int publishAttempts, int transientFailures) throws Exception {
        ResultSet rs = mock(ResultSet.class, withSettings().strictness(org.mockito.quality.Strictness.LENIENT));
        when(rs.getLong("id")).thenReturn(id);
        when(rs.getString("transaction_id")).thenReturn(transactionId);
        when(rs.getString("movement_id")).thenReturn(movementId);
        when(rs.getString("topic")).thenReturn(topic);
        when(rs.getString("payload")).thenReturn(payload);
        when(rs.getString("trace_parent")).thenReturn(traceParent);
        when(rs.getInt("publish_attempts")).thenReturn(publishAttempts);
        when(rs.getInt("transient_failures")).thenReturn(transientFailures);
        when(rs.getString("claim_token")).thenReturn("token-" + id);
        return rs;
    }
}
