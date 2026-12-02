# General ledger and end-of-day batch

accounts-service keeps the mutable `accounts.balance` column that the rest of the system reads, and
alongside it a double-entry journal that explains every change to that column. Migration
`V7__General_ledger.sql` adds the tables, triggers and conversion; code lives in
`com.banking.accountsservice.ledger`.

## Chart of accounts

| Code | Type | Used for |
|---|---|---|
| `CUSTOMER_DEPOSITS` | LIABILITY (control) | Every customer account. A customer leg names the account id; the account balance is credits minus debits on its lines. |
| `CLEARING_NOSTRO` | ASSET | Counter-side of opening deposits and of one-sided (outbound / inbound) payments. |
| `SUSPENSE` | LIABILITY | Counter-side of admin balance overwrites (`MANUAL_ADJUSTMENT`). |
| `OPENING_BALANCE_EQUITY` | EQUITY | Offset for balances that existed when V7 ran (`GL_CONVERSION` entries). |
| `INTEREST_EXPENSE` | EXPENSE | Interest credited to customers at month end. |
| `FEE_INCOME` | INCOME | Monthly maintenance fees. |

All account types (CHECKING, SAVINGS, CREDIT, INVESTMENT) map to the one deposits control. `CREDIT` accounts
still carry non-negative balances in this system, so they are not modelled as receivables.

## Journal model

- `journal_entries`: `operation_id` + `source` (unique), `business_date`, optional `reverses_entry_id`.
- `journal_lines`: `gl_code`, `customer_account_id` (only on `CUSTOMER_DEPOSITS`, enforced by a CHECK),
  `side` (`D`/`C`), `currency`, `amount NUMERIC(19,2) > 0`. Amounts are major units, like `accounts.balance`.

Which journal each path writes (all in the transaction that changes the balance):

| Path | Entry |
|---|---|
| Account opening with funds (`OPENING`) | Dr `CLEARING_NOSTRO`, Cr customer |
| Committed movement between accounts (`MOVEMENT`) | Dr source, Cr destination (one entry for both legs) |
| Committed one-sided movement (`OUTBOUND_PAYMENT`, or inbound) | Dr customer, Cr `CLEARING_NOSTRO` (reversed for inbound) |
| Admin balance overwrite (`MANUAL_ADJUSTMENT`) | delta > 0: Dr `SUSPENSE`, Cr customer; delta < 0: the reverse |
| Month-end interest (`INTEREST`) | Dr `INTEREST_EXPENSE`, Cr customer |
| Maintenance fee (`MAINT_FEE`) | Dr customer, Cr `FEE_INCOME` |
| Reversal (`REVERSAL`) | Contra-entry of any entry, with the opposite balance change on each customer account |

Reservations (`RESERVED`) are holds, not postings, so they are not journaled. Only `COMMIT` is. A compensated
or rejected movement leaves no journal.

### Invariants

Enforced twice:

1. In the application: `JournalDraft` rejects fewer than two lines and any currency whose debits differ
   from credits. `GeneralLedger` methods use `Propagation.MANDATORY`, so a journal can only be written inside
   the caller's transaction.
2. In Postgres: a deferred constraint trigger (`gl_assert_entry_balanced`) runs at commit and rejects an
   entry that has fewer than two lines, is unbalanced in any currency, or carries a customer leg in a currency
   other than the account's. Balance is checked per currency, so 10 USD debit against 10 EUR credit is refused.

Append-only: `UPDATE`, `DELETE` and `TRUNCATE` on both journal tables raise an error (`gl_forbid_mutation`).
Corrections are contra-entries. `GeneralLedger.reverse(entryId, reason)` posts one, applies the opposite balance
change to the customer accounts it touched, writes `account_postings` rows with source `REVERSAL`, and is
idempotent (a second call returns the existing reversal; `reverses_entry_id` is unique). It refuses with 409 if
the reversal would overdraw an account. Call it in its own transaction. It is not exposed over HTTP.

### Migration of existing data

V7 writes one `GL_CONVERSION` entry per account with a non-zero balance: Dr `OPENING_BALANCE_EQUITY`, Cr
`CUSTOMER_DEPOSITS`, so reconciliation is clean immediately after the upgrade. Pre-V7 `account_postings` are
not replayed into the journal.

## Reconciliation

`LedgerReconciliation.check()` compares, for every account, `accounts.balance` against the sum of its customer
journal lines (credits minus debits), and checks that debits equal credits per currency across the whole journal.
It is a single SQL statement per check, so it sees a consistent snapshot while movements commit.

- Admin endpoint: `GET /api/v1/admin/ledger/reconciliation` (ROLE_ADMIN) runs it and returns drifting accounts
  (first 100), the total drift count and any trial-balance break.
- Metrics (Micrometer, exported with the rest of the service metrics):
  `ledger.reconciliation.drift.accounts`, `ledger.reconciliation.trial_balance.breaks`,
  `ledger.reconciliation.last.run.epoch.seconds`. Alert on the first two being above zero.
- Scheduled check: set `ledger.reconciliation.enabled=true` (env `LEDGER_RECONCILIATION_ENABLED`), interval
  `ledger.reconciliation.interval` (default `PT15M`). Drift is logged at ERROR with the first ten accounts.
  The gauges only move when a check runs.

## End-of-day batch

Closes one business date. Trigger it with:

- `POST /api/v1/admin/ledger/eod/close?businessDate=2026-01-30` (ROLE_ADMIN). Without `businessDate` it closes
  every open business day up to today (catch-up). Returns the runs; `alreadyCompleted: true` marks a no-op.
  `GET /api/v1/admin/ledger/eod/runs/{date}` reads a run. Responses: 409 if another worker holds the date,
  422 for a weekend, holiday or future date.
- The cron job: `ledger.eod.enabled=true` (env `LEDGER_EOD_ENABLED`, default **false**; always off in tests),
  `ledger.eod.cron` (default `0 30 23 * * *`) in `ledger.eod.zone` (default UTC). It calls the same catch-up.
  Replicas may all run it: the per-date claim lets exactly one work.

### What a close does, per account

1. **Accrue** (ACTIVE accounts with a positive balance and a configured rate): one row in `interest_accruals`
   with `principal * annual_rate * days / 365` (ACT/365), rounded HALF_EVEN to 8 decimal places. `days` is the
   number of calendar days the close covers: from the business date up to the next business day, so a Friday
   close covers three days and a holiday Monday adds one.
2. **Post interest at month end.** On the last business day of the month, the unposted accruals are summed,
   rounded HALF_EVEN to cents and credited as one `INTEREST` journal (compounding monthly). Accruals are marked
   with the entry id. If the rounded total is zero, the accruals stay unposted and roll into the next month.
   Up to half a cent of rounding per posting is dropped. Accruals for the days after the last business day of
   a month (a weekend spanning two months) belong to the month-end close that covers them.
3. **Monthly maintenance fee** (ACTIVE accounts, same day): the configured fee per account type, charged once per
   calendar month, never more than `balance - held funds`.
4. **Snapshot**: `account_eod_snapshots(account_id, business_date)` with type, status, currency, balance and held
   funds, taken after steps 2 and 3. All accounts opened on or before the date are snapshotted, whatever their status.

Frozen, inactive and closed accounts earn and pay nothing.

### Idempotency and restart

- `eod_runs(business_date)` holds `RUNNING | COMPLETED | FAILED`, a claim token and a lease
  (`ledger.eod.lease-seconds`, default 300, renewed after each batch of 200 accounts).
- A `COMPLETED` date is a no-op. A `FAILED` run, or a `RUNNING` run whose lease expired (the worker died), is
  claimed by the next caller and resumed. A live lease gives 409.
- Each account is processed in its own transaction. Resuming walks all accounts again; every step is guarded by
  a natural key: accrual and snapshot primary keys, deterministic posting operation ids (interest per account and
  date, fee per account and month) over the unique `(account_id, operation_id)` on `account_postings` and unique
  `(operation_id, source)` on `journal_entries`. Repeating an account never double-posts.

### Business calendar and configuration

`ledger.eod.*` (see `application.yml`; interest and fee maps are keyed by account type):

| Property | Default | Meaning |
|---|---|---|
| `enabled` | `false` | Run the cron. The admin endpoint always works. |
| `cron`, `zone` | `0 30 23 * * *`, `UTC` | Schedule and the time zone that defines "today". |
| `weekend` | `SATURDAY,SUNDAY` | Non-business weekdays. |
| `holidays` | none | Extra non-business dates (`2026-12-25,2026-12-28`; env `LEDGER_EOD_HOLIDAYS`). |
| `interest-rates` | `SAVINGS: 0.0250`, `INVESTMENT: 0.0100` | Annual rate as a decimal. Missing types earn nothing. |
| `monthly-fees` | `CHECKING: 0.00` | Fee in account currency units. Zero or missing means no fee. |
| `lease-seconds` | `300` | Time before another worker may take over a run. |

## Tests

- Unit: `InterestCalculatorTest` (ACT/365, HALF_EVEN ties), `BusinessCalendarTest`, `JournalDraftTest`.
- H2 (always run): `GeneralLedgerIntegrationTest` (every path's journal, drift detection, metrics),
  `EodServiceTest` (accrual, month end, fee cap, idempotent rerun, crash and resume, lease), `EodCatchUpTest`.
  H2 has no triggers, so the schema mirror is `src/test/resources/general-ledger-h2.sql`. Keep it in step with V7.
- Postgres (set `MICROSVC_ACCOUNTS_POSTGRES_URL`): `GeneralLedgerPostgresTest` covers the balance and append-only
  triggers, reversal, and the EOD SQL.

## Known limits

- The admin endpoints are not in `contracts/openapi/accounts.yaml` and the gateway does not route them. Call
  accounts-service directly (admin JWT) or add routes and contract entries when they are needed externally.
- Multi-currency journals are balanced per currency, and the GL has no revaluation or FX accounts.
- `account_postings.balance_after` before V7 is not backfilled into journals.
