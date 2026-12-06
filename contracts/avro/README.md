# Avro event schemas

Confluent Schema Registry subjects follow `{topic}-value`.

## Compatibility

Every subject is meant to run with `BACKWARD` compatibility: a new schema must be able to read data written with the previous one (add fields with defaults, never remove or retype a field without a default).

- CI: `scripts/check-avro-compat.py` checks each changed `.avsc` against the PR base version (Avro schema resolution, pinned `avro` package). It runs in the `contract-drift` job of `ci.yml`.
- Runtime: `scripts/schema-registry-compat.sh <registry-url>` sets `BACKWARD` on each `{topic}-value` subject and is idempotent. Run it once the registry is up (for example after the Redpanda healthcheck in Compose, or as a Kubernetes bootstrap job).

| Schema | Topic | Producer | Consumer |
|--------|-------|----------|----------|
| `transaction-event.avsc` | `transaction-events` | transactions-service outbox | notification-service; ai-worker (`backend/ai-service/temporal/held_review_consumer.py`); ClickHouse (analytics overlay) |
| `payment-event.avsc` | `payment-events.v1` | payments-worker outbox | notification-service; ClickHouse (analytics overlay) |
| `movement-lifecycle-event.avsc` | `movement-lifecycle-v1` | transactions-service outbox | ClickHouse (analytics overlay); external consumers (dedupe by `eventId`) |

## Code generation

Do not hand-edit generated types. Regenerate after changing a `.avsc` file.

**Go** (structs with `avro` tags for `github.com/twmb/avro`):

```bash
./scripts/avro-gen.sh
# or: go generate ./backend/notification-service/internal/events/...
```

Output: [`backend/notification-service/internal/events/events_gen.go`](../../backend/notification-service/internal/events/events_gen.go).

**Java** (Apache Avro SpecificRecords in package `com.banking.events`):

```bash
./gradlew :transactions-service:generateAvroJava :payments-service:generateAvroJava
```

Wired into each service’s `compileJava` (`generateAvroJava` task). Output under `build/generated/avro/java`.

## Runtime

Avro is the default for `transaction-events`, `payment-events.v1`, and `movement-lifecycle-v1`. Defaults are `SCHEMA_REGISTRY_URL=http://banking-kafka:8081` and `KAFKA_VALUE_FORMAT=avro`. Set `KAFKA_VALUE_FORMAT=json` to publish UTF-8 JSON instead. Producers register the generated schema and emit Confluent wire format (`0x00` + schema id + Avro binary). Notification-service always configures Schema Registry (same default URL) and decodes transaction/payment Avro with `github.com/twmb/avro` and `github.com/twmb/franz-go/pkg/sr`; legacy JSON payloads are still accepted when the magic byte is absent.

The outbox may still store JSON (legacy transaction JSON, payment JSON, or movement lifecycle JSON matching the Avro field names); Avro encoding happens at publish time. The transactions relay leases one unpublished row (`claimed_until`, `claim_token`) in a short claim transaction, publishes outside it, and marks `published_at` only after the broker ack and only while it still holds the lease, so two replicas do not publish the same row concurrently. Delivery is still at least once (a crash after the ack resends), so consumers must deduplicate. Encode or broker failures retry up to `TRANSACTIONS_OUTBOX_MAX_ATTEMPTS`; exhausted rows are quarantined in Postgres (`failed_at`) so the relay can continue. Published and quarantined rows older than `TRANSACTIONS_OUTBOX_RETENTION_DAYS` / `PAYMENTS_OUTBOX_RETENTION_DAYS` (default 14) are deleted. `movement-lifecycle-v1` has no in-repo service consumer; the ClickHouse Kafka engine (`config/clickhouse/init/020_kafka_sources.sql`, analytics overlay) and any external consumer must deduplicate by `eventId`.

`transaction-event.avsc` carries optional cross-currency fields (`currency`, `credit_amount`, `credit_currency`, `fx_rate`, `fx_quote_id`), all null for same-currency transfers. `amount` is the debit leg in `currency`; `credit_amount` is the credit leg in `credit_currency`. They default to null, so old readers and writers stay compatible.
