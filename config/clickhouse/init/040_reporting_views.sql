-- Reporting views. They read FINAL so at-least-once duplicates never inflate totals.

-- Daily POSTED movement volume by type and currency.
CREATE VIEW IF NOT EXISTS analytics.v_daily_movement_volume AS
SELECT
    toDate(occurred_at) AS day,
    movement_type,
    currency,
    count() AS movements,
    sum(amount) AS total_amount,
    countIf(amount IS NULL) AS unparsable_amounts
FROM analytics.movement_lifecycle_fact FINAL
WHERE status = 'POSTED'
GROUP BY day, movement_type, currency;

-- Daily share of finished movements that were rejected. This is the closest
-- failure rate derivable from Kafka: the disputes service publishes no events
-- to the broker, so a true dispute rate is not available here.
CREATE VIEW IF NOT EXISTS analytics.v_daily_movement_rejection_rate AS
SELECT
    toDate(occurred_at) AS day,
    movement_type,
    countIf(status = 'POSTED') AS posted,
    countIf(status = 'REJECTED') AS rejected,
    if(posted + rejected = 0, 0, rejected / (posted + rejected)) AS rejection_rate
FROM analytics.movement_lifecycle_fact FINAL
WHERE status IN ('POSTED', 'REJECTED')
GROUP BY day, movement_type;

-- Legacy ledger events: daily count and value by type and status.
CREATE VIEW IF NOT EXISTS analytics.v_daily_transaction_volume AS
SELECT
    toDate(occurred_at) AS day,
    transaction_type,
    status,
    count() AS transactions,
    round(sum(amount), 2) AS total_amount
FROM analytics.transaction_events_fact FINAL
GROUP BY day, transaction_type, status;

-- Settled payments per settlement business date and currency (minor units).
CREATE VIEW IF NOT EXISTS analytics.v_settlement_totals AS
SELECT
    settlement_business_date,
    currency,
    count() AS payments,
    sum(amount_minor) AS total_amount_minor
FROM analytics.payment_events_fact FINAL
WHERE status = 'SETTLED' AND settlement_business_date IS NOT NULL
GROUP BY settlement_business_date, currency;

-- Current status of each payment (its latest event) summarised per status/currency.
CREATE VIEW IF NOT EXISTS analytics.v_payment_status_summary AS
SELECT
    latest_status AS status,
    currency,
    count() AS payments,
    sum(amount_minor) AS total_amount_minor
FROM
(
    SELECT
        payment_id,
        argMax(status, occurred_at) AS latest_status,
        argMax(currency, occurred_at) AS currency,
        argMax(amount_minor, occurred_at) AS amount_minor
    FROM analytics.payment_events_fact
    GROUP BY payment_id
)
GROUP BY status, currency;
