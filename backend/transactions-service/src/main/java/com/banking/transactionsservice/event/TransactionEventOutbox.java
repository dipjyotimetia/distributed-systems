package com.banking.transactionsservice.event;

import com.banking.transactionsservice.entity.Transaction;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class TransactionEventOutbox {
    private static final Logger logger = LoggerFactory.getLogger(TransactionEventOutbox.class);
    private static final W3CTraceContextPropagator W3C = W3CTraceContextPropagator.getInstance();
    private static final int ERROR_MAX_LEN = 1000;
    private static final int BATCH_LIMIT = 20;
    /** Serializes the short claim transaction across replicas; see {@link #claimNext()}. */
    private static final long CLAIM_LOCK_KEY = 7_470_110_100_118_001L;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final KafkaTemplate<String, byte[]> kafka;
    private final SchemaRegistryAvroEncoder encoder;
    private final String topic;
    private final boolean publishEnabled;
    private final int maxAttempts;
    private final int retentionDays;
    private final int leaseSeconds;
    private final AtomicReference<Double> oldestSeconds = new AtomicReference<>(0.0);
    private final Counter quarantined;
    // Replaced by the starter's OpenTelemetry bean; the no-op default keeps the stored traceparent as is.
    private Tracer tracer = OpenTelemetry.noop().getTracer(TRACER);
    private static final String TRACER = "com.banking.transactionsservice.outbox";

    public TransactionEventOutbox(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                  KafkaTemplate<String, byte[]> kafka,
                                  SchemaRegistryAvroEncoder encoder, MeterRegistry registry,
                                  @Value("${kafka.topic.transactions:transaction-events}") String topic,
                                  @Value("${transactions.outbox.publish-enabled:true}") boolean publishEnabled,
                                  @Value("${transactions.outbox.max-attempts:5}") int maxAttempts,
                                  @Value("${transactions.outbox.retention-days:14}") int retentionDays,
                                  @Value("${transactions.outbox.lease-seconds:30}") int leaseSeconds) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.kafka = kafka;
        this.encoder = encoder;
        this.topic = topic;
        this.publishEnabled = publishEnabled;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retentionDays = Math.max(1, retentionDays);
        // The lease must outlive one encode + broker send (5 s timeout) with room to spare.
        this.leaseSeconds = Math.max(10, leaseSeconds);
        Gauge.builder("transactions.outbox.oldest.seconds", oldestSeconds, AtomicReference::get).register(registry);
        this.quarantined = Counter.builder("transactions.outbox.quarantined").register(registry);
    }

    @Autowired(required = false)
    void setOpenTelemetry(OpenTelemetry openTelemetry) {
        this.tracer = openTelemetry.getTracer(TRACER);
    }

    public void enqueue(Transaction transaction) {
        jdbc.update("""
                INSERT INTO transactions_service.event_outbox (transaction_id, payload, trace_parent)
                VALUES (?, ?, ?)
                """, transaction.getId(), payload(transaction), currentTraceParent());
    }

    public void enqueueMovement(UUID movementId, String eventId, String payloadJson) {
        jdbc.update("""
                INSERT INTO transactions_service.event_outbox (movement_id, topic, payload, event_key, trace_parent)
                VALUES (?, 'movement-lifecycle-v1', ?, ?, ?)
                ON CONFLICT (event_key) DO NOTHING
                """, movementId, payloadJson, eventId, currentTraceParent());
    }

    @Scheduled(fixedDelayString = "${transactions.outbox.delay-ms:1000}")
    public void publishPending() {
        if (!publishEnabled) {
            return;
        }
        oldestSeconds.set(jdbc.queryForObject("""
                SELECT COALESCE(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - MIN(created_at))), 0)
                FROM transactions_service.event_outbox
                WHERE published_at IS NULL AND failed_at IS NULL
                """, Double.class));
        for (int i = 0; i < BATCH_LIMIT; i++) {
            Pending event = claimNext();
            if (event == null) {
                return;
            }
            String destination = event.topic() == null ? topic : event.topic();
            // The relay runs on a scheduler thread, so the request's trace is restored from the row:
            // a PRODUCER span is started under it and its context is what consumers receive.
            Span span = publishSpan(event, destination);
            try (Scope ignored = span.storeInContext(parentOf(event)).makeCurrent()) {
                byte[] value = encoder.encode(destination, event.payload());
                String key = event.movementId() == null ? event.transactionId() : event.movementId();
                ProducerRecord<String, byte[]> record = new ProducerRecord<>(destination, key, value);
                if (span.getSpanContext().isValid()) {
                    W3C.inject(Context.current(), record, (carrier, name, header) -> {
                        carrier.headers().remove(name);
                        carrier.headers().add(name, header.getBytes(StandardCharsets.US_ASCII));
                    });
                }
                kafka.send(record).get(5, TimeUnit.SECONDS);
                span.end();
            } catch (Exception failure) {
                span.recordException(failure);
                span.setStatus(StatusCode.ERROR, failure.getClass().getSimpleName());
                span.end();
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                boolean quarantinedRow = recordFailure(event, failure);
                if (!quarantinedRow) {
                    logger.warn("Transaction event outbox publish stopped at id {}: {}",
                            event.id(), failure.toString());
                    return;
                }
                continue;
            }
            markPublished(event);
        }
    }

    @Scheduled(fixedDelayString = "${transactions.outbox.cleanup-delay-ms:3600000}")
    public void cleanupPublished() {
        int removed = jdbc.update("""
                DELETE FROM transactions_service.event_outbox
                WHERE (published_at IS NOT NULL
                       AND published_at < CURRENT_TIMESTAMP - CAST(? AS INT) * INTERVAL '1 day')
                   OR (failed_at IS NOT NULL
                       AND failed_at < CURRENT_TIMESTAMP - CAST(? AS INT) * INTERVAL '1 day')
                """, retentionDays, retentionDays);
        if (removed > 0) {
            logger.info("Removed {} settled transaction outbox row(s) older than {} day(s)",
                    removed, retentionDays);
        }
    }

    /**
     * Leases the oldest ready row. The lease is committed before the Kafka send, so another replica
     * skips the row until the lease expires instead of publishing it concurrently. Nothing is claimed
     * while an earlier row is leased elsewhere, which keeps publication in id order across replicas
     * (a row that keeps failing still holds back later rows until it is quarantined).
     *
     * <p>Claims are serialized with a transaction-scoped advisory lock: without it, a concurrent claimer
     * cannot see another's uncommitted lease and would skip ahead to a later row. A relay that does not
     * get the lock claims nothing this round. The lock is held only for the claim, not the send.
     */
    Pending claimNext() {
        UUID token = UUID.randomUUID();
        return transaction.execute(status -> {
            Boolean claimer = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class,
                    CLAIM_LOCK_KEY);
            if (!Boolean.TRUE.equals(claimer)) {
                return null;
            }
            List<Pending> pending = jdbc.query("""
                    UPDATE transactions_service.event_outbox o
                    SET claimed_until = clock_timestamp() + CAST(? AS INT) * INTERVAL '1 second',
                        claim_token = ?
                    WHERE o.id = (
                        SELECT e.id
                        FROM transactions_service.event_outbox e
                        WHERE e.published_at IS NULL AND e.failed_at IS NULL
                          AND (e.claimed_until IS NULL OR e.claimed_until < clock_timestamp())
                          AND NOT EXISTS (
                              SELECT 1 FROM transactions_service.movement_decisions d
                              WHERE d.ledger_id = e.transaction_id AND NOT d.finalized
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM transactions_service.event_outbox earlier
                              WHERE earlier.id < e.id
                                AND earlier.published_at IS NULL AND earlier.failed_at IS NULL
                                AND earlier.claimed_until >= clock_timestamp()
                          )
                        ORDER BY e.id LIMIT 1
                        FOR UPDATE OF e SKIP LOCKED
                    )
                    RETURNING o.id, o.transaction_id, o.movement_id, o.topic, o.payload, o.trace_parent,
                              o.publish_attempts, o.claim_token
                    """, (rs, row) -> new Pending(rs.getLong("id"),
                    rs.getString("transaction_id"), rs.getString("movement_id"), rs.getString("topic"),
                    rs.getString("payload"), rs.getString("trace_parent"), rs.getInt("publish_attempts"),
                    rs.getString("claim_token")), leaseSeconds, token);
            return pending.isEmpty() ? null : pending.getFirst();
        });
    }

    /** @return false when the lease was lost and another relay now owns the row */
    boolean markPublished(Pending event) {
        Integer updated = transaction.execute(status -> jdbc.update("""
                UPDATE transactions_service.event_outbox
                SET published_at = CURRENT_TIMESTAMP, claimed_until = NULL, claim_token = NULL
                WHERE id = ? AND published_at IS NULL AND claim_token = CAST(? AS UUID)
                """, event.id(), event.claimToken()));
        if (updated == null || updated == 0) {
            // The lease expired and another relay reclaimed the row; it will publish again.
            // Consumers already deduplicate, so this is a duplicate send, not a lost event.
            logger.warn("Transaction event outbox lease lost for id {} after publish", event.id());
            return false;
        }
        return true;
    }

    /** @return true when the row was quarantined */
    private boolean recordFailure(Pending event, Exception failure) {
        int attempts = event.publishAttempts() + 1;
        String error = truncate(failure.toString());
        return Boolean.TRUE.equals(transaction.execute(status -> {
            if (attempts >= maxAttempts) {
                int updated = jdbc.update("""
                        UPDATE transactions_service.event_outbox
                        SET publish_attempts = ?, last_error = ?, failed_at = CURRENT_TIMESTAMP,
                            claimed_until = NULL, claim_token = NULL
                        WHERE id = ? AND published_at IS NULL AND failed_at IS NULL
                          AND claim_token = CAST(? AS UUID)
                        """, attempts, error, event.id(), event.claimToken());
                if (updated == 0) {
                    // Lease lost: the relay that reclaimed the row owns its outcome now.
                    return false;
                }
                quarantined.increment();
                logger.error("Transaction event outbox quarantined id {} after {} attempt(s): {}",
                        event.id(), attempts, error);
                return true;
            }
            jdbc.update("""
                    UPDATE transactions_service.event_outbox
                    SET publish_attempts = ?, last_error = ?, claimed_until = NULL, claim_token = NULL
                    WHERE id = ? AND published_at IS NULL AND failed_at IS NULL
                      AND claim_token = CAST(? AS UUID)
                    """, attempts, error, event.id(), event.claimToken());
            return false;
        }));
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= ERROR_MAX_LEN ? value : value.substring(0, ERROR_MAX_LEN);
    }

    static String payload(Transaction transaction) {
        String accountId = transaction.getFromAccountId() != null
                ? transaction.getFromAccountId().toString()
                : transaction.getToAccountId() != null ? transaction.getToAccountId().toString() : "null";
        String timestamp = (transaction.getProcessedAt() != null ? transaction.getProcessedAt() : transaction.getCreatedAt())
                + "Z";
        return "{\"transaction_id\":" + transaction.getId()
                + ",\"account_id\":" + accountId
                + ",\"user_id\":" + transaction.getUserId()
                + ",\"amount\":" + transaction.getAmount().toPlainString()
                + ",\"transaction_type\":\"" + transaction.getType().name()
                + "\",\"status\":\"" + transaction.getStatus().name()
                + "\",\"timestamp\":\"" + timestamp + "\"" + fxFields(transaction) + "}";
    }

    /**
     * Both legs of a cross-currency transfer: {@code amount} and {@code currency} are the debit leg,
     * {@code credit_amount} and {@code credit_currency} the credit leg, with the applied rate and the quote.
     * Absent for same-currency transactions, so their payload is unchanged.
     */
    private static String fxFields(Transaction transaction) {
        if (transaction.getFxQuoteId() == null || transaction.getFxConvertedAmount() == null
                || transaction.getFxRate() == null) {
            return "";
        }
        return ",\"currency\":\"" + transaction.getFxSourceCurrency()
                + "\",\"credit_amount\":\"" + com.banking.transactionsservice.fx.CurrencyMath.format(transaction.getFxConvertedAmount(),
                        transaction.getFxTargetCurrency())
                + "\",\"credit_currency\":\"" + transaction.getFxTargetCurrency()
                + "\",\"fx_rate\":\"" + transaction.getFxRate().toPlainString()
                + "\",\"fx_quote_id\":\"" + transaction.getFxQuoteId() + "\"";
    }

    private Span publishSpan(Pending event, String destination) {
        return tracer.spanBuilder(destination + " publish")
                .setSpanKind(SpanKind.PRODUCER)
                .setParent(parentOf(event))
                .setAttribute("messaging.system", "kafka")
                .setAttribute("messaging.destination.name", destination)
                .setAttribute("messaging.operation.type", "send")
                .startSpan();
    }

    private static Context parentOf(Pending event) {
        if (event.traceParent() == null || event.traceParent().isBlank()) {
            return Context.root();
        }
        return W3C.extract(Context.root(), event.traceParent(), TRACEPARENT);
    }

    private static final TextMapGetter<String> TRACEPARENT = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(String carrier) {
            return List.of("traceparent");
        }

        @Override
        public String get(String carrier, String key) {
            return "traceparent".equals(key) ? carrier : null;
        }
    };

    static String currentTraceParent() {
        AtomicReference<String> value = new AtomicReference<>();
        W3C.inject(Context.current(), value, (carrier, key, header) -> {
            if ("traceparent".equals(key)) {
                carrier.set(header);
            }
        });
        return value.get();
    }

    record Pending(long id, String transactionId, String movementId, String topic, String payload,
                   String traceParent, int publishAttempts, String claimToken) {}
}
