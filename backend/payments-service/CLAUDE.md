# payments-service (Spring Boot, Gradle `:payments-service`) — overlay only

- Not in the base Compose stack. It runs with `docker-compose.payments.yml` / `docker-compose.mq.yml` and the `payments-*` K8s overlays.
- One image has four roles selected by Spring profile: default API, `payment-worker` (Temporal + Artemis MQ), `clearing` (own DB, migrations in `db/clearing`), and `reconciliation`. Check the `@Profile` on a bean before assuming it loads.
- Test: `./gradlew :payments-service:test`. Postgres tests need `PAYMENTS_DB_URL` (+ user/password) and `PAYMENTS_TEST_CLEARING_DB_URL`. Artemis, MQ, Temporal, and Kafka tests have their own `PAYMENTS_TEST_*` gates. All are skipped silently when unset.
- There is no `flywayMigrate` task. Migrations run at startup (`db/migration`, schema `payments`).
- ISO 20022 lives in `iso20022/` (pain.001, pacs.008, camt.053), and SFTP lives in `sftp/` (needs `sftp.enabled=true`).
- Payments are unique on `(customer_id, idempotency_key)`. The worker requires `MOVEMENT_SECRET` (no default).
- Integration: `make test-integration-payments`. There is no replay suite for this service.
- Bump `serviceVersion` for code changes.
