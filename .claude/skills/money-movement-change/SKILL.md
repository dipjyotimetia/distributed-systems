---
name: money-movement-change
description: Checklist for changing money-movement code - ledger gRPC, movement HMAC signing, transactional outbox, idempotency, limits/FX, card authorization or payment posting. Use before editing these paths or reviewing such a change.
paths:
  - "backend/transactions-service/src/main/**"
  - "backend/accounts-service/src/main/java/com/banking/accountsservice/grpc/**"
  - "backend/accounts-service/src/main/java/com/banking/accountsservice/ledger/**"
  - "backend/cards-service/internal/ledger/**"
  - "backend/cards-service/internal/service/**"
  - "backend/payments-service/src/main/**"
  - "contracts/proto/ledger/**"
  - "contracts/openapi/transactions.yaml"
---

# Money-movement change checklist

First read `docs/money-movement-recovery.md`. For limits/FX read `docs/limits-and-fx.md`, and for GL changes read `docs/general-ledger.md`.

## Invariants that must still hold
1. **Atomic outbox:** the ledger row and the outbox event are written in the same DB transaction (`TransactionEventOutbox`). Nothing publishes to Kafka from request code.
2. **Lease safety:** the relay marks a row published only if its `claim_token` still matches. Poison rows go to `failed_at`. If you change the relay, keep `TransactionEventOutboxLeasePostgresTest` meaningful.
3. **Idempotency:** a repeated `Idempotency-Key` with the same fingerprint returns the original result. A different fingerprint is rejected. Cards: `(card_token, idempotency_key)`. Payments: `(customer_id, idempotency_key)`.
4. **Signing:** every ledger call is HMAC-signed with `MOVEMENT_SECRET` (`x-movement-signature`, domain-prefixed `account-movement:v1:`). There is never a fallback to `JWT_SECRET` or a default.
5. **Compensation:** reserve → commit → compensate on failure. A ledger-unavailable error stores nothing, so the client can retry.
6. **Fail modes:** transactions treats fraud as fail-open (configurable), cards as fail-closed, and compliance screening throws when unavailable. Don't change a fail mode silently.
7. **Amounts:** use `BigDecimal` in Java. Proto amounts are positive decimal *strings* that must fit the currency minor unit (`contracts/proto/ledger/ledger.proto`), so never round-trip them through floats. The amount format is part of the HMAC input, so formatting changes break signatures.

## Tests to run
- `./gradlew :transactions-service:test` and `:accounts-service:test`. Postgres variants need `MICROSVC_TX_POSTGRES_URL` / `MICROSVC_ACCOUNTS_POSTGRES_URL` (see each service's `CLAUDE.md` and `.github/workflows/ci.yml`).
- `make replay-gate SERVICE=transactions-service` and `SERVICE=accounts-service`.
- For end-to-end recovery: `make test-integration-temporal` (see `tests/integration/README.md`), or `make chaos-compose` for fault scenarios.
- Contract change: `scripts/check-movement-contract.py`, then regenerate per `contracts/CLAUDE.md`.

Bump `serviceVersion` for each Java service touched.
