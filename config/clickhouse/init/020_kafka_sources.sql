-- Kafka table engine sources. Column names and types mirror the Avro field
-- names exactly (AvroConfluent maps by name); tests/analytics/test_ddl_matches_avro.py
-- fails when these drift from contracts/avro/*.avsc.
-- Producers write Confluent wire format (0x00 + schema id + Avro binary); the
-- engine resolves schemas through the Redpanda Schema Registry.
-- The hostname `redpanda` is the Compose service name; the Kubernetes analytics
-- overlay defines a Service with the same name so this SQL is identical in both.
-- One consumer per topic; up to 100 undecodable messages per block are skipped
-- instead of stalling the stream.

CREATE TABLE IF NOT EXISTS analytics.kafka_transaction_events
(
    transaction_id   Int64,
    account_id       Nullable(Int64),
    user_id          Int64,
    amount           Float64,
    transaction_type String,
    status           String,
    timestamp        String,
    currency         Nullable(String),
    credit_amount    Nullable(String),
    credit_currency  Nullable(String),
    fx_rate          Nullable(String),
    fx_quote_id      Nullable(String)
)
ENGINE = Kafka
SETTINGS
    kafka_broker_list = 'redpanda:9092',
    kafka_topic_list = 'transaction-events',
    kafka_group_name = 'clickhouse-analytics-transaction-events',
    kafka_format = 'AvroConfluent',
    format_avro_schema_registry_url = 'http://redpanda:8081',
    kafka_num_consumers = 1,
    kafka_skip_broken_messages = 100;

CREATE TABLE IF NOT EXISTS analytics.kafka_movement_lifecycle
(
    schemaVersion Int32,
    eventId       String,
    movementId    String,
    type          String,
    fromAccountId Nullable(Int64),
    toAccountId   Nullable(Int64),
    money         Tuple(currency String, amount String),
    status        String,
    occurredAt    String
)
ENGINE = Kafka
SETTINGS
    kafka_broker_list = 'redpanda:9092',
    kafka_topic_list = 'movement-lifecycle-v1',
    kafka_group_name = 'clickhouse-analytics-movement-lifecycle',
    kafka_format = 'AvroConfluent',
    format_avro_schema_registry_url = 'http://redpanda:8081',
    kafka_num_consumers = 1,
    kafka_skip_broken_messages = 100;

CREATE TABLE IF NOT EXISTS analytics.kafka_payment_events
(
    version                Int32,
    eventId                String,
    paymentId              String,
    customerId             Int64,
    amountMinor            Int64,
    currency               String,
    status                 String,
    clearingReference      Nullable(String),
    settlementBusinessDate Nullable(String),
    occurredAt             String
)
ENGINE = Kafka
SETTINGS
    kafka_broker_list = 'redpanda:9092',
    kafka_topic_list = 'payment-events.v1',
    kafka_group_name = 'clickhouse-analytics-payment-events',
    kafka_format = 'AvroConfluent',
    format_avro_schema_registry_url = 'http://redpanda:8081',
    kafka_num_consumers = 1,
    kafka_skip_broken_messages = 100;
