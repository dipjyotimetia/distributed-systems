# transactions-service (Spring Boot, Gradle `:transactions-service`)

- Customer money movements. It calls the accounts ledger (gRPC, `ACCOUNTS_GRPC_ADDRESS`) and fraud (gRPC), applies limits/FX (`limits/`, `fx/`), handles held reviews and agent mandates, and serves the transaction query gRPC on `:9095`.
- Test: `./gradlew :transactions-service:test --tests '*ClassName'`. Bump `serviceVersion` in `gradle.properties` for any code change.
- Postgres tests need `MICROSVC_TX_POSTGRES_URL` plus the `MICROSVC_TX_*` overrides set in `.github/workflows/ci.yml`. Without them they are skipped silently.
- H2 tests load `movement-decisions-h2.sql` plus selected migrations, with the outbox relay off and `KAFKA_VALUE_FORMAT=json`.
- Migrations: `src/main/resources/db/migration/V<N>__*.sql`, schema `transactions_service`. Add new versions; never edit applied ones.
- Avro, OpenAPI, and proto classes are all generated into `build/`, so nothing is checked in. Edit `contracts/`.

## Invariants (read `docs/money-movement-recovery.md` before touching these)
- The ledger row and the outbox event (`event/TransactionEventOutbox.java`) are written in **one DB transaction**. Never publish to Kafka directly from request code.
- Outbox relay: leases one row (`claimed_until` + `claim_token`), sends outside the claim transaction, and marks it published only if the token still matches. Poison rows are quarantined via `failed_at`.
- `Idempotency-Key` must match `[A-Za-z0-9._:-]{1,128}`. The fingerprint is type+from+to+amount(scale 2)+description (`service/Idempotency.java`).
- `MOVEMENT_SECRET` signs ledger calls. The mandate key is derived from it (`mandates/MandateSigner.java`). There is no fallback.
- Fraud fails open unless `FRAUD_FAIL_OPEN=false`. Compliance screening (`PaymentComplianceService`) throws when the provider is unreachable.
- `ErrorSpikeFilter` is **on unless `ERROR_SPIKE_ENABLED=false`**: 503s for 30% of requests at minutes :10–11 and :40–41. Check this before debugging "random" 503s locally.
