# Transaction limits, holds and FX

Implemented in `transactions-service`. Contract: `contracts/openapi/transactions.yaml`.

## Outbound limits

Withdrawals and transfers (anything with a source account) count against three limits per customer. Deposits are never limited.

| Limit | Meaning |
|---|---|
| `PER_TRANSACTION` | One movement may not exceed the maximum (inclusive). |
| `DAILY` | Recorded outbound total for the current day, plus this movement, may not exceed the limit (inclusive). The day runs from local midnight in `transactions.limits.zone` (`Australia/Sydney` by default, since limits are in AUD), so a daylight-saving day is 23 or 25 hours long. |
| `VELOCITY` | At most N outbound movements in a rolling window (for example 20 in 10 minutes). |

Evaluation order is per-transaction, daily, velocity; the first breach is reported.

### Configuration

`transactions.limits.tiers.<tier>` in `application.yml` defines `daily-limit`, `per-transaction-max`, `velocity-count`, `velocity-window` and `hold-threshold`. Omit a key for no limit on that dimension. `default-tier` applies to every customer without an override. `transactions.limits.enabled=false` (env `TRANSACTIONS_LIMITS_ENABLED`) turns the whole feature off.

Amounts are denominated in `transactions.limits.currency` (AUD). A movement in another currency is converted at the configured mid rate; if no rate exists it is rejected with `LIMIT_CURRENCY_UNSUPPORTED` (fail closed).

**Which currency a movement is in.** Typed `/api/v1/movements` carry a currency. The legacy endpoints do not, and accounts default to USD, so transactions-service asks the accounts HTTP API for the source account's currency (`AccountCurrencyClient`, `GET /api/v1/accounts/{id}` with the caller's JWT, cached because an account's currency does not change; `accounts.service.url`). The result is stored on the transaction (`source_currency`) so a held transaction released later by an operator uses it. If the lookup fails the request is refused with a retryable `503 ACCOUNT_CURRENCY_UNAVAILABLE`; an account the caller cannot see is `404`. The ledger gRPC `GetAccount` does not return a currency and the proto was not changed.

Per-customer overrides live in `transactions_service.customer_limit_overrides` (one row per `user_id`). A non-null column replaces the tier value, a null column inherits it, and `tier` selects a different tier (an unknown name falls back to the default tier). `velocity_window_seconds` is capped at seven days by a CHECK constraint. There is no API for managing overrides yet; operators write the table directly. A change applies to the next movement.

Tiers are per customer, not per account type: the ledger's `GetAccountResponse` does not expose the account type, and adding it would need regenerated Go stubs. Resolving a tier from the account type is a follow-up; it only needs a different source for `LimitService.limitsFor`.

### Atomicity under concurrency

`LimitService.authorize` runs inside the database transaction that performs the movement. It takes `SELECT ... FOR UPDATE` on the customer's row in `customer_limit_locks` (created on first use with `INSERT ... ON CONFLICT DO NOTHING`), reads usage from `limit_events`, and evaluates the policy. `LimitService.record` inserts the usage row in the same transaction, after the ledger accepted the reservation. The row lock is held until commit, so a second movement for the same customer waits and then sees the first one's usage. Two parallel transfers cannot both pass the same daily limit or velocity window. A rollback (ledger rejection, crash) removes the usage row with the movement. `record` is idempotent per reference (the operation ID or movement ID), so retries count once.

The lock is held across the ledger reservation call (4 s deadline), so one customer's outbound movements are serialized and each waiter holds a pooled connection. To keep that bounded:

- On PostgreSQL the wait for the row is capped by a transaction-local `lock_timeout` (`transactions.limits.lock-timeout`, 1.5 s), run under a savepoint so the timeout does not abort the caller's transaction. A timeout becomes `LimitBusyException`: `503` problem+json with code `LIMIT_CHECK_BUSY` on the legacy endpoints, and a deferred retry (`LIMIT_BUSY`, due again in 2 s, not a spin) in the movements worker.
- The Hikari pool is sized explicitly (`TRANSACTIONS_DB_POOL_SIZE`, default 20) with a 5 s connection timeout so callers fail fast instead of queueing.

`limit_events` rows are pruned when the customer records new usage: anything older than seven days, or older than the customer's velocity window if that is longer.

Both money-movement paths use it:

- `MovementCoordinator` (legacy `/api/v1/transactions/transfer`, `withdraw`, `create`): checked inside the durable reserve transaction, before the ledger call. A refusal (limit, busy, quote) is caught inside that transaction, which marks the decision `ABORTED` and finalized in the same commit, so no `COMPENSATE` call is made for a reservation that never existed.
- `CustomerMovements` (`/api/v1/movements`): see below.

### Typed movements path

Evaluating the limit again on every reserve retry would be unsafe: a retry after `LEDGER_UNRESOLVED` or a crash could reject a movement whose earlier, idempotent ledger reservation actually succeeded, leaving the funds held forever. So the limit is charged exactly once, durably, before the first ledger call:

1. `submit` checks the per-transaction maximum and the hold threshold up front for a new outbound movement. A breach rolls back the insert and answers `422` with `LIMIT_EXCEEDED` (or `REVIEW_REQUIRED_UNSUPPORTED`, below); retries of an existing key skip this and return their outcome.
2. The first `RESERVE` pass calls `LimitService.charge` (authorize and record, keyed by the movement ID) and commits. A breach rejects the movement with reason `LIMIT_EXCEEDED_<LIMIT>`; that is safe because nothing has been reserved yet. Lock timeout defers the pass.
3. Every later pass sees the charge (`isCharged`) and goes straight to the ledger, never re-evaluating limits.
4. A definite ledger refusal (not found, inactive, currency mismatch, insufficient funds) deletes the charge with `LimitService.release` in the same transaction as the `REJECTED` transition.

The typed path has no operator step, so it cannot hold. A new outbound movement at or above the hold threshold is refused up front with `422 REVIEW_REQUIRED_UNSUPPORTED`; the customer can use the legacy transfer or withdraw endpoint, which holds it. Adding a `HELD` stage here would need a stage and CHECK change plus operator endpoints for movements.

### Error shape

The legacy endpoints answer `422` with `application/problem+json`:

```json
{
  "status": 422,
  "detail": "Amount exceeds the remaining daily outbound limit",
  "code": "LIMIT_EXCEEDED",
  "limit": "DAILY",
  "limitValue": "50000.00",
  "used": "49000.00",
  "requested": "2000.00",
  "currency": "AUD"
}
```

`code` is stable; `limit` is `PER_TRANSACTION`, `DAILY` or `VELOCITY`. The transfer and withdrawal endpoints also reject an over-maximum amount before calling fraud or the ledger. `/api/v1/movements` answers with its own `MovementError` (`{code, message}`).

## HELD transactions

A transfer or withdrawal at or above `hold-threshold` is saved with status `HELD` and returns `201` with `status: HELD`. Nothing else moves: no ledger reservation and no limit usage. A held transaction survives restarts because it is just a `transactions` row, and an `Idempotency-Key` retry returns the same held row. The legacy transaction event is published with status `HELD`, and again with `CANCELLED` if it is rejected; a release produces the usual `COMPLETED` event from the movement.

An operator (JWT role `ADMIN`) resolves it, and the acting user is stored in `transactions.resolved_by`:

- `POST /api/v1/transactions/admin/{id}/release` claims the row atomically with `HELD` to `PENDING` **and** `movement_posting = true`. The customer cancel query only matches `movement_posting = false`, so a customer cannot cancel a transaction that is mid-release, and two concurrent releases cannot both run. Then the ordinary movement runs, and limits are evaluated at release time. If it fails, the row is put back to `HELD` (and `resolved_by` cleared) **if and only if no `movement_decisions` row references it**. A decision row with that `ledger_id` exists only once the reservation transaction committed; from then on the movement's own recovery (`READY_TO_POST`, the reconciler) owns the row. This is decided from row state, not from the exception type, so a `503` "requires reconciliation" after a rolled-back reservation also returns the row to `HELD`. An optimistic `@Version` was not added: the claim is already a single conditional update and every competing writer goes through conditional updates.
- `POST /api/v1/transactions/admin/{id}/reject` moves it to `CANCELLED`. Money never moved, so there is nothing to reverse.

## FX

`POST /api/v1/transactions/fx/quotes` with `sourceCurrency`, `targetCurrency` and optional `sourceAmount` returns a rate lock: `quoteId`, `rate`, `midRate`, `spreadBps`, `createdAt`, `expiresAt` (30 s by default, `transactions.fx.quote-ttl`) and, when an amount was sent, an indicative `targetAmount`.

- Rates come from `FxRateProvider`. The only implementation, `ConfiguredFxRateProvider`, reads `transactions.fx.rates` (mid rates; inverse pairs are derived). It makes no network calls.
- The customer rate is `mid * (1 - spreadBps / 10000)`, scaled to 8 decimals HALF_EVEN.
- Converted amount is `source * rate` with `BigDecimal`, rounded HALF_EVEN to the target currency's ISO 4217 minor unit (`java.util.Currency`: JPY 0, AUD 2, KWD 3). The source amount may not have more decimals than the source currency allows (`FX_AMOUNT_PRECISION`).
- A quote belongs to the customer who requested it and is single use. `FxQuoteService.consume` marks it used with a conditional `UPDATE ... WHERE consumed_at IS NULL AND expires_at > now`, so one of several concurrent callers wins. Consumption runs inside the movement's database transaction, so a failed movement leaves the quote usable.
- Quotes that expired more than a day ago are deleted in batches of 500 by a scheduled job (`transactions.fx.prune-delay-ms`).
- Errors: `FX_QUOTE_NOT_FOUND` (404, also for another customer's quote), `FX_QUOTE_EXPIRED` (422), `FX_QUOTE_ALREADY_USED` (409), `FX_RATE_UNAVAILABLE` (422), `FX_SAME_CURRENCY`, `FX_INVALID_CURRENCY` (400), `FX_QUOTE_CURRENCY_MISMATCH` (422: the quote's currencies are not the source and destination accounts' currencies).

The transfer request accepts an optional `quoteId`. The service validates the quote against the accounts' currencies, computes the converted amount, and fills `fx_quote_id`, `fx_rate`, `fx_source_currency`, `fx_target_currency` and `fx_converted_amount` (the `amount` column is the source leg) on the `Transaction`. The quote is part of the idempotency fingerprint.

### What does not work yet: cross-currency settlement

The ledger's `MovementRequest` carries one amount and debits and credits that same amount. Accounts in different currencies are rejected with `CURRENCY_MISMATCH`.

So FX transfers are priced and validated and then stopped at the ledger boundary: `AccountsServiceClient.requireCrossCurrencySettlement()` always throws, and the transfer fails with `422` `CROSS_CURRENCY_UNSUPPORTED` before any money moves. The quote is not consumed, so the customer keeps the lock until it expires. **Behaviour change:** the legacy ledger path used to report `CURRENCY_MISMATCH` as a `400` insufficient-funds rejection; it now maps to the same `422 CROSS_CURRENCY_UNSUPPORTED`. The `fx_*` columns, entity fields, quote consumption in `MovementCoordinator` and tests are in place so that lifting the guard is the only change in this service.

Follow-up (accounts-service and `contracts/proto/ledger`, coordinated with the double-entry GL work):

1. Add per-leg amounts and currencies to the reserve/post/release commands (for example `to_amount` and `to_currency`, additive), include them in the HMAC and in the stored reservation, and credit the destination in its own currency.
2. Return the account currency (and type) from `GetAccount`, regenerate the Go stubs in `backend/cards-service/gen/ledger`, and drop the HTTP currency lookup.
3. Post the FX conversion through an FX position account in the GL so both legs balance per currency.
4. Remove `requireCrossCurrencySettlement` and decide what happens to a quote's rate lock if a held FX transfer is released after the quote has expired (today the rate recorded at hold time would be honoured).

## Data

Migrations: `V11__Limits_and_fx_quotes.sql` (`customer_limit_overrides`, `customer_limit_locks`, `limit_events`, `fx_quotes`; portable SQL that the H2 unit tests load too), `V12__Held_status_and_fx_columns.sql` (allows `HELD` through a `NOT VALID` CHECK, adds `source_currency`, `resolved_by` and the `fx_*` columns) and `V13__Validate_transaction_status_check.sql` (validates that CHECK without blocking writes).

Unit tests run on H2 in PostgreSQL mode (`MODE=PostgreSQL` in `application-test.yml`) because the lock and usage inserts use `ON CONFLICT DO NOTHING`. H2 has no `lock_timeout`; the timeout mapping is tested through H2's own lock timeout, which surfaces as the same Spring exception family.
