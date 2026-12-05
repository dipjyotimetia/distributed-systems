# accounts-service (Spring Boot, Gradle `:accounts-service`)

- Owns accounts, the **ledger gRPC server** (`grpc/`, port `LEDGER_GRPC_PORT` 9092), the general ledger (EOD, reconciliation in `ledger/`), and statement exports (`statements/`).
- Build/test from the repo root: `./gradlew :accounts-service:test --tests '*ClassName'`. Bump `serviceVersion` in `gradle.properties` for any code change.
- Postgres tests are skipped silently unless the env var is set: `MICROSVC_ACCOUNTS_POSTGRES_URL` (ledger and reservations), `STATEMENTS_TEST_DATABASE_URL` (statement jobs). The setup is in `.github/workflows/ci.yml`.
- H2 unit tests don't run Flyway. They load selected migrations plus the hand-written `src/test/resources/*-h2.sql`. Keep those in sync when the schema changes.
- Migrations: `src/main/resources/db/migration/V<N>__Description.sql`, schema `accounts_service`, JPA `ddl-auto: validate`. Never edit an applied migration; add the next `V<N>`.
- `statements/generated/` is checked-in protobuf (DO NOT EDIT). Regenerate with `bash scripts/workflow-proto.sh`, which also regenerates disputes-service.
- OpenAPI interfaces are generated at build time from `contracts/openapi/accounts.yaml` into `build/`. Edit the spec, not the generated classes.

## Invariants
- `MOVEMENT_SECRET` (≥32 bytes, no fallback, separate from `JWT_SECRET`) verifies the HMAC in gRPC metadata `x-movement-signature`. Callers are transactions, cards, and payments-worker.
- Compose enables the `mtls` profile. Ledger callers must be in `MTLS_ALLOWED_CLIENTS`. A new caller needs a cert and an allowlist entry.
- The **statement-worker** is this same image with profile `statement-worker` and `LEDGER_GRPC_ENABLED=false`, on Temporal queue `accounts-statement-exports`. A change to statements code ships in both containers.
- Keep OpenTelemetry instrumentation (`jdbc:otel:` datasource, OTel agent).
