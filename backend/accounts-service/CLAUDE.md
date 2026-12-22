# accounts-service (Spring Boot, Gradle `:accounts-service`)

- Owns accounts, the **ledger gRPC server** (`grpc/`, port `LEDGER_GRPC_PORT` 9092), the general ledger (EOD, reconciliation in `ledger/`), and statement exports (`statements/`).
- Build/test from the repo root: `./gradlew :accounts-service:test --tests '*ClassName'`. Bump `serviceVersion` in `gradle.properties` for any code change.
- Postgres tests are skipped silently unless the env var is set: `MICROSVC_ACCOUNTS_POSTGRES_URL` (ledger and reservations), `STATEMENTS_TEST_DATABASE_URL` (statement jobs). The setup is in `.github/workflows/ci.yml`.
- `StatementWorkflowTest` replays recorded histories (`src/test/resources/temporal`). If a workflow change fails it, use `Workflow.getVersion` rather than recording them again.
- H2 unit tests don't run Flyway. They load selected migrations plus the hand-written `src/test/resources/*-h2.sql`. Keep those in sync when the schema changes.
- Migrations: `src/main/resources/db/migration/V<N>__Description.sql`, schema `accounts_service`, JPA `ddl-auto: validate`. Never edit an applied migration; add the next `V<N>`.
- `statements/generated/` is checked-in protobuf (DO NOT EDIT). Regenerate with `bash scripts/workflow-proto.sh`, which also regenerates disputes-service.
- OpenAPI interfaces are generated at build time from `contracts/openapi/accounts.yaml` into `build/`. Edit the spec, not the generated classes.

## Invariants
- `MOVEMENT_SECRET` (≥32 bytes, no fallback, separate from `JWT_SECRET`) verifies the HMAC in gRPC metadata `x-movement-signature`. Callers are transactions, cards, and payments-worker.
- Compose enables the `mtls` profile. Ledger callers must be in `MTLS_ALLOWED_CLIENTS`. A new caller needs a cert and an allowlist entry. Identities in `MTLS_DEBIT_ONLY_CLIENTS` (default `cards-service`) may only send debit-only movements (source set, no destination, no FX); others get `PERMISSION_DENIED`. HMAC golden vectors: `LedgerSignatureVectorsTest` (callers sign the scale-2 amount).
- Period statements are stored as JSON by the statement worker; `/statement-jobs/{id}/document` renders that JSON as a PDF on request (`statements/document/StatementPdf.java`), with the name and address read from user-service using the customer's own token.
- **Credit cards:** an account with `credit_limit` is a credit card: its balance may be negative and its legs post to `CARD_RECEIVABLES`. Use `MovementReservations.available` for spendable funds, never `balance - held`. Code is in `creditcard/`; rules are in `docs/general-ledger.md`.
- **Two customers:** a movement locks its source with `findOwnedForUpdate(id, userId)`. The destination must have the same owner unless the caller names the other owner in the signed `to_user_id`; otherwise the answer is `NOT_FOUND`. `ResolveAccount` finds the owner from a BSB and account number. See `docs/general-ledger.md`.
- A customer's `initialBalance` is capped at `accounts.max-customer-opening-balance` (default 10000.00), since it posts Dr `CLEARING_NOSTRO` like a cash deposit; above the cap needs `ROLE_ADMIN`, otherwise 400.
- `GET /api/v1/accounts/products` reads `ledger.eod.interest-rates` and `ledger.eod.monthly-fees`. Do not keep a second rate table. A nickname is a label only; it does not change balance, status, or product.
- Responses carry `bsb` from `accounts.bsb` (`BANK_BSB`, default the placeholder 999001, not a BSB issued by AusPayNet; keep it the same in transactions-service). New accounts get a random 9-digit number; accounts opened before that keep their 12 digits.
- A new account with no currency is `AUD`. Any other code must be ISO 4217, otherwise 400. Existing rows keep their currency.
- Account and balance responses include `heldAmount` (sum of `RESERVED` reservations that debit the account) and `availableBalance` (posted balance minus that hold). `balance` stays the posted ledger balance.
- No config fallbacks: `JWT_SECRET` (≥32 bytes, checked at startup), `DB_USERNAME`, `DB_PASSWORD` must be set. CORS allows only explicit `CORS_ALLOWED_ORIGINS` (empty by default; `*` refused).
- The **statement-worker** is this same image with profile `statement-worker` and `LEDGER_GRPC_ENABLED=false`, on Temporal queue `accounts-statement-exports`. A change to statements code ships in both containers.
- `POST /api/v1/accounts/{id}/export-statement`, when S3 is unset, returns the account plus its newest 500 postings (oldest first) and `entriesTruncated` when older rows were left out. A complete period is the statement job.
- Balance reads do not call Plaid, exchange rates, or Moody's unless that provider's credentials and URL are all set (`PLAID_CLIENT_ID`, `PLAID_SECRET`, `PLAID_BASE_URL`; `EXCHANGE_RATES_APP_ID`, `EXCHANGE_RATES_URL`; `MOODYS_API_KEY`, `MOODYS_API_URL`). There are no placeholder keys or default vendor hosts.
- Keep OpenTelemetry instrumentation (`jdbc:otel:` datasource, OTel agent).
