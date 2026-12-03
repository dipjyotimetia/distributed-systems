-- Fact tables (MergeTree family). Kafka delivery is at least once and the
-- outboxes can resend after a crash, so every fact table is a ReplacingMergeTree
-- whose sort key contains the event's identity; duplicates collapse on merge and
-- the reporting views read with FINAL.

-- Legacy ledger completion events (topic transaction-events,
-- contracts/avro/transaction-event.avsc).
CREATE TABLE IF NOT EXISTS analytics.transaction_events_fact
(
    transaction_id   Int64,
    account_id       Nullable(Int64),
    user_id          Int64,
    amount           Float64,
    transaction_type LowCardinality(String),
    status           LowCardinality(String),
    occurred_at      DateTime64(3, 'UTC'),
    -- Cross-currency transfers only (NULL otherwise): amount is the debit leg in currency, credit_amount the
    -- credit leg in credit_currency. Existing deployments need the columns added (ALTER TABLE ... ADD COLUMN).
    currency         Nullable(String),
    credit_amount    Nullable(String),
    credit_currency  Nullable(String),
    fx_rate          Nullable(String),
    fx_quote_id      Nullable(String),
    ingested_at      DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(ingested_at)
PARTITION BY toYYYYMM(occurred_at)
ORDER BY (toDate(occurred_at), transaction_id, status);

-- Customer movement lifecycle (topic movement-lifecycle-v1,
-- contracts/avro/movement-lifecycle-event.avsc). Consumers dedupe by event_id.
CREATE TABLE IF NOT EXISTS analytics.movement_lifecycle_fact
(
    schema_version  Int32,
    event_id        String,
    movement_id     String,
    movement_type   LowCardinality(String),
    from_account_id Nullable(Int64),
    to_account_id   Nullable(Int64),
    currency        LowCardinality(String),
    amount          Nullable(Decimal(38, 4)), -- NULL when amount_raw is not a decimal
    amount_raw      String,
    status          LowCardinality(String),
    occurred_at     DateTime64(3, 'UTC'),
    ingested_at     DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(ingested_at)
PARTITION BY toYYYYMM(occurred_at)
ORDER BY (toDate(occurred_at), movement_id, event_id);

-- Payment lifecycle (topic payment-events.v1,
-- contracts/avro/payment-event.avsc). amount_minor is in the currency's minor unit.
CREATE TABLE IF NOT EXISTS analytics.payment_events_fact
(
    version                  Int32,
    event_id                 String,
    payment_id               String,
    customer_id              Int64,
    amount_minor             Int64,
    currency                 LowCardinality(String),
    status                   LowCardinality(String),
    clearing_reference       Nullable(String),
    settlement_business_date Nullable(Date),
    occurred_at              DateTime64(3, 'UTC'),
    ingested_at              DateTime DEFAULT now()
)
ENGINE = ReplacingMergeTree(ingested_at)
PARTITION BY toYYYYMM(occurred_at)
ORDER BY (toDate(occurred_at), payment_id, event_id);
