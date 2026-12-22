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
- Converted amount is `source * rate` with `BigDecimal`, rounded **DOWN** to the target currency's ISO 4217 minor unit (`java.util.Currency`: JPY 0, AUD 2). Rounding always favours the bank, so converting back and forth cannot gain: with HALF_EVEN, 1 JPY became 0.01 USD and then 2 JPY. A transfer or quote whose credit rounds down to zero is refused with `422` `FX_AMOUNT_TOO_SMALL`. (Limit accounting still converts to the nearest minor unit, `CurrencyMath.convertNearest`, because no money moves there.)
- The amount is checked as sent, never rounded to fit: more decimals than the source currency allows (10.005 AUD, 1000.004 JPY) is `422` `FX_AMOUNT_PRECISION` on a quote request with `sourceAmount`, and `422` `AMOUNT_PRECISION` on a transfer (any transfer, with or without a quote). The legacy transfer DTO reads the amount as a `Double`, and `BigDecimal.valueOf` of it is the shortest text that identifies it, so the check sees what the caller typed; `Transaction` itself rounds to two decimals HALF_UP afterwards, which is why the check must come first.
- A currency the ledger cannot settle (more than two decimals, e.g. KWD) is refused at quote time with `422` `FX_CURRENCY_UNSUPPORTED`; there is no KWD pair in `transactions.fx.rates`.
- A quote belongs to the customer who requested it and is single use. `FxQuoteService.consume` marks it used with a conditional `UPDATE ... WHERE consumed_at IS NULL AND expires_at > now`, so one of several concurrent callers wins. Consumption runs inside the movement's database transaction, so a failed movement leaves the quote usable.
- Quotes that expired more than a day ago are deleted in batches of 500 by a scheduled job (`transactions.fx.prune-delay-ms`).
- Errors: `FX_QUOTE_NOT_FOUND` (404, also for another customer's quote), `FX_QUOTE_EXPIRED` (422), `FX_QUOTE_ALREADY_USED` (409), `FX_RATE_UNAVAILABLE` (422: no rate for the pair), `FX_SAME_CURRENCY`, `FX_INVALID_CURRENCY` (400), `FX_QUOTE_CURRENCY_MISMATCH` (422: the quote's currencies are not the source and destination accounts' currencies), `FX_AMOUNT_PRECISION`, `FX_AMOUNT_TOO_SMALL`, `FX_CURRENCY_UNSUPPORTED` (all 422, above) and `FX_RATE_MISMATCH` (422: the ledger's own conversion of the amount at the quoted rate differs from the quote, which should not happen for a quote this service priced).

The transfer request accepts an optional `quoteId`. The service validates the quote against the accounts' currencies, computes the converted amount, and fills `fx_quote_id`, `fx_rate`, `fx_source_currency`, `fx_target_currency` and `fx_converted_amount` (the `amount` column is the source leg) on the `Transaction`. The quote is part of the idempotency fingerprint.

### Cross-currency settlement

A transfer between accounts in different currencies needs a quote. With a valid, unexpired, unused `quoteId` the service consumes the quote and sends the ledger one cross-currency movement: it debits the source account `amount` in the source currency and credits the destination account the converted amount in its own currency. The transfer response carries `fxQuoteId`, `fxRate`, `fxSourceCurrency`, `fxTargetCurrency` and `fxConvertedAmount`; the transaction event carries both legs in optional Avro fields (`currency`, `credit_amount`, `credit_currency`, `fx_rate`, `fx_quote_id`).

- The quote is consumed inside the movement's database transaction, so a movement that fails leaves it usable until it expires. A *sequential* retry with the same `Idempotency-Key` finds the first attempt's transaction before looking at the quote and replays it, so it does not consume another quote. A *concurrent* retry (sent while the first request is still running) waits on the customer's limit lock (or, for a held transfer, on the quote row), and when it finds the quote already used it looks the key up again: if a transaction exists for that user and key it replays that transaction (`MovementCoordinator` and `TransferHoldService.hold` throw `IdempotentReplayException`, which `TransactionService` turns into the replay; it waits up to about two seconds for a still-`PENDING` first request to settle, otherwise the usual `503` "requires reconciliation"). If there is no such transaction the quote was used by a different request and the answer is `409` `FX_QUOTE_ALREADY_USED`. The web client treats a used quote on a keyed transfer as possibly its own earlier attempt: it keeps the quote and the key and tells the customer to check their transactions.
- A transfer between different currencies without a quote still fails with `422` `CROSS_CURRENCY_UNSUPPORTED`; the message now says a quote is required. A quote whose currencies do not match the accounts is `FX_QUOTE_CURRENCY_MISMATCH`.
- The ledger re-validates the movement: both currencies must match the accounts, each amount must fit its currency's minor unit (and the 2-decimal ledger column), and the credit must equal `debit * rate` rounded DOWN to the destination currency's minor unit exactly, with no tolerance. A disagreement is reported as `FX_RATE_MISMATCH`, a credit of zero as `FX_AMOUNT_TOO_SMALL`, a malformed command (`INVALID_ARGUMENT`) as `422` `MOVEMENT_INVALID`, and a refused signature (`PERMISSION_DENIED`, a deployment problem) as `502` `LEDGER_REFUSED_REQUEST`.
- Limits are evaluated on the source leg in the source currency, as for any transfer.
- A transfer at or above the hold threshold consumes the quote when it is held, and the rate recorded then is honoured at release, even if the quote's own expiry has passed. The released movement does not consume the quote a second time. The honoured rate is bounded by `transactions.fx.held-rate-max-age` (default 24h, measured from when the hold was recorded): releasing a held FX transfer after that cancels it (status `CANCELLED`, a cancellation event is published, nothing moved) and answers `422` `FX_HELD_RATE_EXPIRED`, so a hold is not a free option on the rate. The customer has to transfer again with a new quote.
- The ledger posts one journal entry per conversion, balanced in each currency, through two FX position accounts (see `general-ledger.md`).
- The movement decision stores the credit leg (`V14__Movement_decision_fx_leg.sql`), so recovery replays the reservation with the exact amounts, rate and quote it was made with.

Limits of the design: only the typed same-currency movement API (`/api/v1/movements`) stays same-currency; cross-currency goes through the legacy transfer with `quoteId`. Currencies with 3 decimals (KWD) are not supported because the ledger column has scale 2; they are refused when the quote is requested. Quotes are priced from `transactions.fx.rates`; there is no live rate feed and no revaluation of the FX position.

### Follow-up

Return the account currency (and type) from the ledger's `GetAccount`, regenerate the Go stubs in `backend/cards-service/gen/ledger`, and drop the HTTP currency lookup (`AccountCurrencyClient`) that `transactions-service` and cards still use to learn an account's currency. Until then the transfer path asks that lookup for both accounts' currencies and the ledger re-checks them at reserve time.

## Data

Migrations: `V11__Limits_and_fx_quotes.sql` (`customer_limit_overrides`, `customer_limit_locks`, `limit_events`, `fx_quotes`; portable SQL that the H2 unit tests load too), `V12__Held_status_and_fx_columns.sql` (allows `HELD` through a `NOT VALID` CHECK, adds `source_currency`, `resolved_by` and the `fx_*` columns) and `V13__Validate_transaction_status_check.sql` (validates that CHECK without blocking writes).

Unit tests run on H2 in PostgreSQL mode (`MODE=PostgreSQL` in `application-test.yml`) because the lock and usage inserts use `ON CONFLICT DO NOTHING`. H2 has no `lock_timeout`; the timeout mapping is tested through H2's own lock timeout, which surfaces as the same Spring exception family.

## Payments to saved payees

A payment to a BSB and account, PayID or BPAY biller takes the same per-payment limit, daily limit and
review hold as a transfer in AUD. Two more checks can refuse it:

- fraud-service declines amounts over `FRAUD_MAX_AMOUNT` (transfers and payee payments) or
  `FRAUD_MAX_WITHDRAWAL` (cash withdrawals). The service defaults are 1,000 and 500. Compose sets
  20,000 and 2,000 so that rent and similar payments work; Kubernetes keeps the defaults.
- compliance refuses blocked accounts and payees before any money moves.
