# payments-service (Spring Boot, Gradle `:payments-service`) — overlay only

- Not in the base Compose stack. It runs with `docker-compose.payments.yml` / `docker-compose.mq.yml` and the `payments-*` K8s overlays.
- One image has four roles selected by Spring profile: default API, `payment-worker` (Temporal + Artemis MQ), `clearing` (own DB, migrations in `db/clearing`), and `reconciliation`. Check the `@Profile` on a bean before assuming it loads.
- Test: `./gradlew :payments-service:test`. Postgres tests need `PAYMENTS_DB_URL` (+ user/password) and `PAYMENTS_TEST_CLEARING_DB_URL`. Artemis, MQ, Temporal, and Kafka tests have their own `PAYMENTS_TEST_*` gates. All are skipped silently when unset.
- There is no `flywayMigrate` task. Migrations run at startup (`db/migration`, schema `payments`).
- ISO 20022 lives in `iso20022/` (pain.001, pacs.008, camt.053), and SFTP lives in `sftp/` (needs `sftp.enabled=true`).
- An outbound payment may carry `merchantCategory` (four digits). Fraud screening uses it; an omitted category uses `PAYMENTS_FRAUD_MCC` (default `4829`). The idempotency key includes the category, so a retry with a different code is a conflict. pain.001 has no category and keeps the default.
- Payments are unique on `(customer_id, idempotency_key)`. The worker requires `MOVEMENT_SECRET` (no default).
- Integration: `make test-integration-payments`. There is no replay suite for this service.
- Bump `serviceVersion` for code changes.
- Known trade-off: `PaymentSteps.process` holds a `SELECT … FOR UPDATE` row lock and a pooled connection across the fraud gRPC, compliance HTTP and ledger gRPC calls (each ≤4 s). The lock is what serialises overlapping activity attempts for one payment. Ledger moves are idempotent by operation id, but moving the remote calls out of the transaction needs a conditional-update design and Postgres tests (`PAYMENTS_DB_URL`) first. Size the worker and connection pools for it.
- Business days are `SETTLEMENT_WEEKDAYS` (default Mon–Fri; `run-payments*.sh` sets all seven because its cutoff is minutes away on any day) in `SETTLEMENT_ZONE`, closing at `SETTLEMENT_CUTOFF` (`settlement/BusinessDay`, no holidays). Settlements after Friday's cutoff or at the weekend are dated Monday. There is no weekend export or reconciliation run.
- A pain.001 with a future `ReqdExctnDt` is rejected (`400 INVALID_PAIN001`). There is no scheduler for future-dated payments.
- Fraud screening scores outbound payments under MCC `PAYMENTS_FRAUD_MCC` (default `4829`, money transfer).
