-- Materialized views move rows from each Kafka source into its fact table.
-- Timestamps arrive as ISO-8601 strings; the legacy transaction event's
-- timestamp is historically a LocalDateTime with a trailing Z, which
-- parseDateTime64BestEffort accepts.

CREATE MATERIALIZED VIEW IF NOT EXISTS analytics.mv_transaction_events
TO analytics.transaction_events_fact AS
SELECT
    transaction_id,
    account_id,
    user_id,
    amount,
    transaction_type,
    status,
    parseDateTime64BestEffort(timestamp, 3, 'UTC') AS occurred_at,
    currency,
    credit_amount,
    credit_currency,
    fx_rate,
    fx_quote_id
FROM analytics.kafka_transaction_events;

CREATE MATERIALIZED VIEW IF NOT EXISTS analytics.mv_movement_lifecycle
TO analytics.movement_lifecycle_fact AS
SELECT
    schemaVersion AS schema_version,
    eventId AS event_id,
    movementId AS movement_id,
    type AS movement_type,
    fromAccountId AS from_account_id,
    toAccountId AS to_account_id,
    tupleElement(money, 'currency') AS currency,
    toDecimal128OrNull(tupleElement(money, 'amount'), 4) AS amount,
    tupleElement(money, 'amount') AS amount_raw,
    status,
    parseDateTime64BestEffort(occurredAt, 3, 'UTC') AS occurred_at
FROM analytics.kafka_movement_lifecycle;

CREATE MATERIALIZED VIEW IF NOT EXISTS analytics.mv_payment_events
TO analytics.payment_events_fact AS
SELECT
    version,
    eventId AS event_id,
    paymentId AS payment_id,
    customerId AS customer_id,
    amountMinor AS amount_minor,
    currency,
    status,
    clearingReference AS clearing_reference,
    toDateOrNull(settlementBusinessDate) AS settlement_business_date,
    parseDateTime64BestEffort(occurredAt, 3, 'UTC') AS occurred_at
FROM analytics.kafka_payment_events;
