# Transaction limits, holds and FX

Implemented in `transactions-service`. Contract: `contracts/openapi/transactions.yaml`.

## Outbound limits

Withdrawals and transfers (anything with a source account) count against three limits per customer. Deposits are never limited.

| Limit | Meaning |
|---|---|
| `PER_TRANSACTION` | One movement may not exceed the maximum (inclusive). |
| `DAILY` | Recorded outbound total for the current day, plus this movement, may not exceed the limit (inclusive). The day starts at midnight in `transactions.limits.zone` (UTC by default). |
| `VELOCITY` | At most N outbound movements in a rolling window (for example 20 in 10 minutes). |

Evaluation order is per-transaction, daily, velocity; the first breach is reported.

### Configuration

`transactions.limits.tiers.<tier>` in `application.yml` defines `daily-limit`, `per-transaction-max`, `velocity-count`, `velocity-window` and `hold-threshold`. Omit a key for no limit on that dimension. `default-tier` applies to every customer without an override. `transactions.limits.enabled=false` (env `TRANSACTIONS_LIMITS_ENABLED`) turns the whole feature off.

Amounts are denominated in `transactions.limits.currency` (AUD). The legacy endpoints carry no currency and are taken to be in that currency. Typed movements in another currency are converted at the configured mid rate; if no rate exists the movement is rejected with `LIMIT_CURRENCY_UNSUPPORTED` (fail closed).

Per-customer overrides live in `transactions_service.customer_limit_overrides` (one row per `user_id`). A non-null column replaces the tier value, a null column inherits it, and `tier` selects a different tier (an unknown name falls back to the default tier). There is no API for managing overrides yet; operators write the table directly. A change applies to the next movement.

Tiers are per customer, not per account type: the ledger's `GetAccountResponse` does not expose the account type, and adding it would need regenerated Go stubs. Resolving a tier from the account type is a follow-up; it only needs a different source for `LimitService.limitsFor`.

### Atomicity under concurrency

`LimitService.authorize` runs inside the database transaction that performs the movement. It takes `SELECT ... FOR UPDATE` on the customer's row in `customer_limit_locks` (created on first use with `INSERT ... ON CONFLICT DO NOTHING`), reads usage from `limit_events`, and evaluates the policy. `LimitService.record` inserts the usage row in the same transaction, after the ledger accepted the reservation. The row lock is held until commit, so a second movement for the same customer waits and then sees the first one's usage. Two parallel transfers cannot both pass the same daily limit or velocity window. A rollback (ledger rejection, crash) removes the usage row with the movement. `record` is idempotent per reference (the operation ID or movement ID), so retries count once.

The lock is held across the ledger reservation call (4 s deadline), so one customer's outbound movements are serialized. Different customers do not contend.

Both money-movement paths use it:

- `MovementCoordinator` (legacy `/api/v1/transactions/transfer`, `withdraw`, `create`): checked inside the durable reserve transaction, before the ledger call.
- `CustomerMovements` (`/api/v1/movements`): checked in the `RESERVE` worker step. A breach rejects the movement with reason code `LIMIT_EXCEEDED_<LIMIT>` (or `LIMIT_CURRENCY_UNSUPPORTED`).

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

`code` is stable; `limit` is `PER_TRANSACTION`, `DAILY` or `VELOCITY`. The transfer and withdrawal endpoints also reject an over-maximum amount before calling fraud or the ledger.

## HELD transfers

A transfer at or above `hold-threshold` is saved with status `HELD` and returns `201` with `status: HELD`. Nothing else happens: no ledger reservation, no limit usage, no event. A held transfer survives restarts because it is just a `transactions` row, and an `Idempotency-Key` retry returns the same held row.

An operator (JWT role `ADMIN`) resolves it:

- `POST /api/v1/transactions/admin/{id}/release` claims the row with an atomic `HELD` to `PENDING` update, so concurrent releases cannot both run, then runs the ordinary movement. Limits are evaluated at release time. If the movement is rejected (limit, funds, ledger) the row goes back to `HELD`; if the outcome needs reconciliation (`503`) the row stays in the normal recovery flow described in `money-movement-recovery.md`.
- `POST /api/v1/transactions/admin/{id}/reject` moves it to `CANCELLED`. Money never moved, so there is nothing to reverse.

Held transfers are not offered on the typed `/api/v1/movements` path, which is asynchronous and has no operator step. Per-transaction maximum still applies before a hold is created.

## FX

`POST /api/v1/transactions/fx/quotes` with `sourceCurrency`, `targetCurrency` and optional `sourceAmount` returns a rate lock: `quoteId`, `rate`, `midRate`, `spreadBps`, `createdAt`, `expiresAt` (30 s by default, `transactions.fx.quote-ttl`) and, when an amount was sent, an indicative `targetAmount`.

- Rates come from `FxRateProvider`. The only implementation, `ConfiguredFxRateProvider`, reads `transactions.fx.rates` (mid rates; inverse pairs are derived). It makes no network calls.
- The customer rate is `mid * (1 - spreadBps / 10000)`, scaled to 8 decimals HALF_EVEN.
- Converted amount is `source * rate` with `BigDecimal`, rounded HALF_EVEN to the target currency's ISO 4217 minor unit (`java.util.Currency`: JPY 0, AUD 2, KWD 3). The source amount may not have more decimals than the source currency allows (`FX_AMOUNT_PRECISION`).
- A quote belongs to the customer who requested it and is single use. `FxQuoteService.consume` marks it used with a conditional `UPDATE ... WHERE consumed_at IS NULL AND expires_at > now`, so one of several concurrent callers wins. Consumption runs inside the movement's database transaction, so a failed movement leaves the quote usable.
- Errors: `FX_QUOTE_NOT_FOUND` (404, also for another customer's quote), `FX_QUOTE_EXPIRED` (422), `FX_QUOTE_ALREADY_USED` (409), `FX_RATE_UNAVAILABLE` (422), `FX_SAME_CURRENCY`, `FX_INVALID_CURRENCY` (400).

The transfer request accepts an optional `quoteId`. The service validates the quote, computes the converted amount, and fills `fx_quote_id`, `fx_rate`, `fx_source_currency`, `fx_target_currency` and `fx_converted_amount` (the `amount` column is the source leg) on the `Transaction`. The quote is part of the idempotency fingerprint.

### What does not work yet: cross-currency settlement

The ledger's `MovementRequest` carries one amount and debits and credits that same amount. Accounts in different currencies are rejected with `CURRENCY_MISMATCH`, and a quote for a pair the accounts do not actually hold would be settled 1:1 in the source amount. `GetAccountResponse` does not return the account currency, so transactions-service cannot tell the difference.

So FX transfers are priced and validated and then stopped at the ledger boundary: `AccountsServiceClient.requireCrossCurrencySettlement()` always throws, and the transfer fails with `422` `CROSS_CURRENCY_UNSUPPORTED` before any money moves. The quote is not consumed, so the customer keeps the lock until it expires. The legacy ledger path also now maps `CURRENCY_MISMATCH` to the same code instead of reporting insufficient funds. The `fx_*` columns, entity fields, quote consumption in `MovementCoordinator` and tests are in place so that lifting the guard is the only change in this service.

Follow-up (accounts-service and `contracts/proto/ledger`, coordinated with the double-entry GL work):

1. Add per-leg amounts and currencies to the reserve/post/release commands (for example `to_amount` and `to_currency`, additive), include them in the HMAC and in the stored reservation, and credit the destination in its own currency.
2. Return the account currency (and type) from `GetAccount`, regenerate the Go stubs in `backend/cards-service/gen/ledger`, and validate the quote's currencies against the accounts.
3. Post the FX conversion through an FX position account in the GL so both legs balance per currency.
4. Remove `requireCrossCurrencySettlement` and decide what happens to a quote's rate lock if a held FX transfer is released after the quote has expired (today the rate recorded at hold time would be honoured).

## Data

Migrations: `V11__Limits_and_fx_quotes.sql` (`customer_limit_overrides`, `customer_limit_locks`, `limit_events`, `fx_quotes`; portable SQL that the H2 unit tests load too) and `V12__Held_status_and_fx_columns.sql` (allows `HELD`, adds the `fx_*` columns). `limit_events` rows older than seven days are pruned when a customer records new usage.

Unit tests run on H2 in PostgreSQL mode (`MODE=PostgreSQL` in `application-test.yml`) because the lock and usage inserts use `ON CONFLICT DO NOTHING`.
