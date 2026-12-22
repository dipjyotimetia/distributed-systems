# transactions-service (Spring Boot, Gradle `:transactions-service`)

- Customer money movements. It calls the accounts ledger (gRPC, `ACCOUNTS_GRPC_ADDRESS`) and fraud (gRPC), applies limits/FX (`limits/`, `fx/`), handles held reviews and agent mandates, and serves the transaction query gRPC on `:9095`.
- Test: `./gradlew :transactions-service:test --tests '*ClassName'`. Bump `serviceVersion` in `gradle.properties` for any code change.
- Postgres tests need `MICROSVC_TX_POSTGRES_URL` plus the `MICROSVC_TX_*` overrides set in `.github/workflows/ci.yml`. Without them they are skipped silently.
- H2 tests load `movement-decisions-h2.sql` plus selected migrations, with the outbox relay off and `KAFKA_VALUE_FORMAT=json`.
- Migrations: `src/main/resources/db/migration/V<N>__*.sql`, schema `transactions_service`. Add new versions; never edit applied ones.
- Avro, OpenAPI, and proto classes are all generated into `build/`, so nothing is checked in. Edit `contracts/`.

## Invariants (read `docs/money-movement-recovery.md` before touching these)
- The ledger row and the outbox event (`event/TransactionEventOutbox.java`) are written in **one DB transaction**. Never publish to Kafka directly from request code.
- Outbox relay: leases one row (`claimed_until` + `claim_token`), sends outside the claim transaction, and marks it published only if the token still matches. Only deterministic failures count toward quarantine (`failed_at`); transient ones (broker/registry unavailable, timeouts) back off via `claimed_until`, which also holds later rows back to keep ordering.
- Movement worker: unresolved or failing movements go to `REVIEW_REQUIRED` after `transactions.movements.max-attempts` / `max-age`; operators compensate or resume them in SQL (`docs/money-movement-recovery.md`).
- `Idempotency-Key`: the legacy `/transactions` endpoints and mandate payments accept `[A-Za-z0-9._:-]{1,128}` (`service/Idempotency.java`); `/api/v1/movements` accepts any printable ASCII, `[!-~]{1,128}` (`CustomerMovements.submit`). The legacy fingerprint is type+from+to+amount(scale 2)+description, plus the FX quote id when there is one. Category, merchant category code and counterparty are stored on the first request and are not part of the fingerprint. Legacy keys are optional unless `TRANSACTIONS_REQUIRE_IDEMPOTENCY_KEY=true`. The response `currency` is the stored source-account currency and is not part of that fingerprint. Deposits, withdrawals, and transfers record it; a null currency is a row from before it was stored.
- `MOVEMENT_SECRET` signs ledger calls. The mandate key is derived from it (`mandates/MandateSigner.java`). There is no fallback.
- Fraud fails open unless `FRAUD_FAIL_OPEN=false`. Legacy transfers send fraud the request's merchant category when the caller sent one. Otherwise legacy and `/api/v1/movements` transfers send the fixed MCC `FRAUD_TRANSFER_MERCHANT_CATEGORY` (default 4829), and deposits and withdrawals on both paths send 6011 (`TransactionService.merchantCategory`).
- Payee payments (`payees/`, `POST /api/v1/transactions/payments`) are one-sided `WITHDRAWAL` rows with `payment_rail` and `payee_destination`: the money settles against clearing and never reaches another customer, because the ledger only moves money within one owner (accounts `CLAUDE.md`). A BSB equal to `transactions.payees.bank-bsb` is refused for that reason. Fraud screens them as `TRANSFER`. AUD only. `BANK_BSB` must match accounts-service.
- BPAY billers are the invented list in `application.yml` (`transactions.payees.billers`). CRNs are checked with Mod 10, version 1 only.
- `created_at` goes out as a UTC time with no zone. Clients must read it as UTC (`toDate` in `frontend/src/lib/format.ts`).
- External providers are opt-in. Without `PAYMENT_COMPLY_BASE_URL`, compliance uses the local rule (refuse accounts in `PAYMENT_COMPLY_BLOCKED_ACCOUNTS`, approve the rest); with it, the provider decides and screening throws when it is unreachable. Stripe/PayPal notifications are sent only when `PAYMENT_STRIPE_URL` / `PAYMENT_PAYPAL_URL` are set.
- `JWT_SECRET`, `DB_USERNAME` and `DB_PASSWORD` have no defaults; startup fails without them.
- `ErrorSpikeFilter` is **off unless `ERROR_SPIKE_ENABLED=true`**. When on, it returns 503 for 30% of requests at minutes :10–11 and :40–41.
