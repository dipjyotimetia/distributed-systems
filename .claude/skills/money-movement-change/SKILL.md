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

These invariants span services. Each service's `CLAUDE.md` has the local detail (outbox lease mechanics, idempotency-key formats, HMAC golden vectors). `docs/money-movement-recovery.md` explains the recovery model behind them; `docs/limits-and-fx.md` covers limits/FX and `docs/general-ledger.md` the GL.

## Invariants that must still hold
1. **Atomic outbox:** the ledger row and the outbox event are written in one DB transaction, and nothing publishes to Kafka from request code. Otherwise a crash between the write and the publish loses or invents an event.
2. **Idempotency:** a repeated `Idempotency-Key` with the same fingerprint returns the original result, and a different fingerprint is rejected. Cards are keyed on `(card_token, idempotency_key)`, payments on `(customer_id, idempotency_key)`. Clients retry on ambiguous errors, and this is what stops a retry moving money twice.
3. **Signing:** every ledger call is HMAC-signed with `MOVEMENT_SECRET` (`x-movement-signature`, domain prefix `account-movement:v1:`), with no fallback to `JWT_SECRET` or a default. A shared or default secret would let anyone holding a token forge ledger movements.
4. **Compensation:** reserve → commit → compensate on failure. A ledger-unavailable error stores nothing, so the client can retry safely.
5. **Fail modes:** transactions treats fraud as fail-open (configurable), cards as fail-closed, and compliance screening throws when unavailable. Each choice decides who carries the risk during an outage, so a change to one belongs in the PR description.
6. **Amounts:** `BigDecimal` in Java. Proto amounts are positive decimal *strings* that fit the currency minor unit (`contracts/proto/ledger/ledger.proto`), so never round-trip them through floats. The amount format is part of the HMAC input, so a formatting change breaks signatures.

## Tests that exercise these
- `./gradlew :transactions-service:test` and `:accounts-service:test`. The Postgres variants need `MICROSVC_TX_POSTGRES_URL` / `MICROSVC_ACCOUNTS_POSTGRES_URL` (see each service's `CLAUDE.md` and `.github/workflows/ci.yml`); without them they skip silently.
- `make replay-gate SERVICE=transactions-service` and `SERVICE=accounts-service`.
- End-to-end recovery: `make test-integration-temporal` (see `tests/integration/README.md`), or `make chaos-compose` for fault scenarios.
- Contract change: `scripts/check-movement-contract.py`, then regenerate per `contracts/CLAUDE.md`.
