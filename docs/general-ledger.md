# General ledger and end-of-day batch

accounts-service keeps the mutable `accounts.balance` column that the rest of the system reads, and
alongside it a double-entry journal that explains every change to that column. Migration
`V7__General_ledger.sql` adds the tables, triggers and conversion; code lives in
`com.banking.accountsservice.ledger`.

## Chart of accounts

| Code | Type | Used for |
|---|---|---|
| `CUSTOMER_DEPOSITS` | LIABILITY (control) | Every customer account except credit cards. A customer leg names the account id; the account balance is credits minus debits on its lines. |
| `CARD_RECEIVABLES` | ASSET (control) | Credit card accounts (V13): what cardholders owe. The same sign convention, so an account that owes money has a negative balance. |
| `CLEARING_NOSTRO` | ASSET | Counter-side of opening deposits and of one-sided (outbound / inbound) payments. |
| `SUSPENSE` | LIABILITY | Counter-side of admin balance overwrites (`MANUAL_ADJUSTMENT`). |
| `OPENING_BALANCE_EQUITY` | EQUITY | Offset for balances that existed when V7 ran, or that were written without a journal (`GL_CONVERSION` entries). |
| `INTEREST_EXPENSE` | EXPENSE | Interest credited to customers at month end. |
| `INTEREST_INCOME` | INCOME | Interest charged on credit cards (V13). |
| `FEE_INCOME` | INCOME | Monthly maintenance fees and credit card late fees. |
| `FX_POSITION_BOUGHT` | LIABILITY | Cross-currency movements: credited with the source-currency amount the bank received from the customer (V8). |
| `FX_POSITION_SOLD` | ASSET | Cross-currency movements: debited with the destination-currency amount the bank paid out to the customer (V8). |

An account is a credit card when `accounts.credit_limit` is set. Every other account maps to the deposits control and
cannot be overdrawn, including `CREDIT` accounts without a limit, which are prepaid. `GeneralLedger` picks the control
account for each customer leg. The set of
`gl_code` values is a CHECK constraint on `journal_lines` (`journal_line_gl_code`), not a foreign key, so an
unknown code is rejected without a lookup; `gl_accounts` is reference data for reporting.

## Journal model

- `journal_entries`: `operation_id` + `source` (unique), `business_date`, optional `reverses_entry_id`, and the
  `txid` of the transaction that created it.
- `journal_lines`: `gl_code`, `customer_account_id` (always on a control account and only there, enforced by a CHECK),
  `side` (`D`/`C`), `currency`, `amount NUMERIC(19,2) > 0`. Amounts are major units, like `accounts.balance`.
  The scale is 2 in the database for every currency. The EOD batch rounds to the currency's own scale
  (`Currency.getDefaultFractionDigits`, via `LedgerCurrency.scale`: 0 for JPY, 2 for USD), capped at 2 because of
  the column, so 3-decimal currencies such as KWD are rounded to 2 places.
- `business_date` is the open business date when the entry was posted (see Business date and cutoff).

Which journal each path writes (all in the transaction that changes the balance):

| Path | Entry |
|---|---|
| Account opening with funds (`OPENING`) | Dr `CLEARING_NOSTRO`, Cr customer. Treated like a cash deposit: a customer's `initialBalance` is capped at `accounts.max-customer-opening-balance` (default 10000.00); above the cap needs an `ADMIN` caller, anyone else gets 400 |
| Committed movement between accounts (`MOVEMENT`) | Dr source, Cr destination (one entry for both legs) |
| Committed cross-currency movement (`FX_MOVEMENT`) | Dr source (source currency), Cr `FX_POSITION_BOUGHT` (source currency), Dr `FX_POSITION_SOLD` (destination currency), Cr destination (destination currency); one entry, balanced in each currency |
| Committed one-sided movement (`OUTBOUND_PAYMENT`, or inbound) | Dr customer, Cr `CLEARING_NOSTRO` (reversed for inbound) |
| Admin balance overwrite (`MANUAL_ADJUSTMENT`) | delta > 0: Dr `SUSPENSE`, Cr customer; delta < 0: the reverse |
| Month-end interest (`INTEREST`) | Dr `INTEREST_EXPENSE`, Cr customer |
| Maintenance fee (`MAINT_FEE`) | Dr customer, Cr `FEE_INCOME` |
| Credit card interest (`CARD_INTEREST`) | Dr card, Cr `INTEREST_INCOME` |
| Credit card late fee (`CARD_LATE_FEE`) | Dr card, Cr `FEE_INCOME` |
| Reversal (`REVERSAL`) | Contra-entry of a `OPENING`, `MOVEMENT`, `FX_MOVEMENT`, `OUTBOUND_PAYMENT`, `MANUAL_ADJUSTMENT` or `MAINT_FEE` entry. An `FX_MOVEMENT` reversal swaps every line, the `FX_POSITION_*` legs included, so it stays balanced in each currency and returns the original amounts (no revaluation at today's rate) |
| Conversion / repair (`GL_CONVERSION`) | Dr or Cr `OPENING_BALANCE_EQUITY` against the customer |

### Credit cards

`POST /api/v1/accounts/credit-cards` decides at once: the limit is approved when the customer's monthly surplus would
repay all of it in 36 equal repayments at the card's rate (`CreditAssessment`). Income and expenses are not stored.
A customer has at most one open card (`one_open_credit_card`). Terms come from `credit-card.*` in `application.yml`,
and the rate is copied to `credit_card_terms` when the card is opened.

- Available credit is `balance + credit_limit - held`, checked when a purchase is reserved. Interest and fees may take
  a card past its limit; new purchases are then refused until it is repaid.
- A card only pays for purchases, which cards-service sends as one-sided `ApplyMovement` debits. A movement with a
  destination, an outbound payment and any movement sent with a currency (withdrawals) is refused with
  `CREDIT_CARD_PURCHASES_ONLY`. transactions-service refuses the same before it calls the ledger. Money can move to a card.
- The end-of-day close runs `CreditCardCycle` for each card. At month end it cuts a statement: the closing balance, a
  minimum repayment (the larger of $25 and 2%, or all of it when less is owed) and a due date 25 days later. When the
  due date is closed, the credits since the statement decide its outcome: `PAID`, `MINIMUM`, or `MISSED`, which adds a
  $20 late fee.
- Interest accrues on the daily balance only from the day a statement was not paid in full until a later one is, and
  is charged at month end. A real card would usually also charge interest back to each purchase date; this one does not.
- Compose turns the nightly close on (`LEDGER_EOD_ENABLED`, 11 pm Sydney). Kubernetes leaves it off by default.

### Payments between two customers

A movement carries the payer's `user_id`, and `MovementReservations` locks the source with
`findOwnedForUpdate(id, user_id)`, so nobody can move money out of an account they do not own. The destination must
belong to the same user unless the movement also names its owner in `to_user_id`; an account that belongs to anyone
else is `NOT_FOUND`. `to_user_id` is part of the HMAC canonical string (`:to-user:<id>`), so it cannot be added or
changed on the way. It is refused on a one-sided movement, for the payer's own id, and on `ApplyOutboundAud`.

`ResolveAccount` turns a BSB and account number into the account id, its owner, currency and whether it can receive
money. It has its own signed string (`account-resolve:v1:<bsb>:<number>`). transactions-service calls it when a payee
is saved and again for every payment, so a payment always goes to the account's current owner.

A caller may also send the statement text for each side (`from_narrative`, `to_narrative`, signed as
`:text:<base64>:<base64>`). It is stored with the hold and copied to `account_postings.description` at commit.

### Who may sign which movement

Every ledger caller shares `MOVEMENT_SECRET`, so the HMAC proves "a trusted service" but not which one. With the
`mtls` profile the ledger also maps the caller's certificate identity (CN or DNS SAN) to the movement shapes it may
request: identities in `MTLS_DEBIT_ONLY_CLIENTS` (`ledger.grpc.tls.debit-only-clients`, default `cards-service`)
may only send debit-only movements (source account set, no destination, no FX) and get `PERMISSION_DENIED`
otherwise. transactions-service and payments-worker are not listed and keep full access. With mTLS off there is no
caller identity and every correctly signed movement is accepted, as before.

Reservations (`RESERVED`) are holds, not postings, so they are not journaled. Only `COMMIT` is. A compensated
or rejected movement leaves no journal.

### Invariants

Enforced twice:

1. In the application: `JournalDraft` rejects fewer than two lines and any currency whose debits differ
   from credits. `GeneralLedger` methods use `Propagation.MANDATORY`, so a journal can only be written inside
   the caller's transaction.
2. In Postgres:
   - a deferred constraint trigger on `journal_entries` (`gl_assert_entry_balanced`) runs once per entry at
     commit and rejects an entry that has fewer than two lines, is unbalanced in any currency, or carries a
     customer leg in a currency other than the account's. Balance is checked per currency, so 10 USD debit
     against 10 EUR credit is refused;
   - a `BEFORE INSERT` trigger on `journal_lines` rejects a line whose entry was created by a different
     transaction (`journal_entries.txid` against `txid_current()`), so a committed entry cannot be extended later;
   - append-only triggers: `UPDATE`, `DELETE` and `TRUNCATE` on both journal tables raise an error
     (`gl_forbid_mutation`).

The triggers are created after the conversion backfill in V7, so the backfill is not checked row by row; the
conversion tests below assert that it reconciles.

### Who can edit history

The triggers block edits by every role, including the owner, short of dropping the trigger. As defence in depth,
V7 also runs `REVOKE UPDATE, DELETE, TRUNCATE` on both journal tables from `accounts_service_user` when that role
is not the table owner. In the default Compose and Kubernetes setups the service connects as the same role that
runs Flyway, which owns the tables, so the REVOKE does nothing there and the triggers are the only guard. Recommended
production setup: run migrations as a separate owner role and give the application role only `SELECT, INSERT` on the
journal tables (the REVOKE then applies automatically on the next migration; re-run it by hand when roles change).

### Reversal

`GeneralLedger.reverse(entryId, reason)` posts a contra-entry, applies the opposite balance change to the customer
accounts it touched, writes `account_postings` rows with source `REVERSAL`, and is idempotent (a second call
returns the existing reversal; `reverses_entry_id` is unique). It runs in its own transaction and is not exposed
over HTTP. Rules, all answered with 409:

- Accounts are locked with `findByIdForUpdate` and changed through the entity, in id order.
- Every touched account must be `ACTIVE`.
- For a credit card the checks below count its limit as available funds.
- A reversal that debits an account needs `balance - held funds - amount >= 0` (the check is `next - held >= 0`
  for negative deltas), so a reversal cannot take funds that are reserved for a pending movement.
- `INTEREST`, `CARD_INTEREST`, `GL_CONVERSION` and `REVERSAL` entries cannot be reversed. Interest is tied to accrual rows and the
  carry (reversing it would double-count on the next posting); conversions and repairs are corrections already; a
  reversal is not itself reversed (post the original again as a new operation).

### Migration of existing data

V7 writes one `GL_CONVERSION` entry per account with a non-zero balance: Dr `OPENING_BALANCE_EQUITY`, Cr
`CUSTOMER_DEPOSITS` (the reverse for a negative balance), so reconciliation is clean immediately after the upgrade.
Pre-V7 `account_postings` are not replayed into the journal. `GeneralLedgerMigrationPostgresTest` migrates a
database to V6, seeds zero, positive, negative and two-currency accounts, applies V7 and asserts a clean
reconciliation.

### Rolling deploys and repair

A pod that still runs the pre-ledger code keeps writing `accounts.balance` without journal lines. During a
rolling update that happens after V7 has run, so those writes drift from the journal. Two measures:

- The accounts-service Deployment uses `strategy: Recreate` so old pods are gone before new ones start (the only
  change to the manifest; image tags are untouched). For other platforms, drain all old instances (scale to zero
  or stop traffic and wait for in-flight writes) before the first new instance runs V7.
- `POST /api/v1/admin/ledger/repair` (ROLE_ADMIN) fixes drift that still happened. For each account whose balance
  differs from its journal it locks the account, re-checks, and posts a `GL_CONVERSION` top-up against
  `OPENING_BALANCE_EQUITY`; it returns the repaired accounts. It is idempotent and safe to run twice or
  concurrently. It is never automatic: a drift after cutover is also what a real bug looks like, so run it only
  after reading the reconciliation report.

Demo data: `database/migrations/user-service/V2__Seed_simulation_users.sql` inserts accounts directly into
`accounts_service.accounts` (and transactions into `transactions_service.transactions`), which breaks the
one-schema-per-service rule. Nothing in this repository applies `database/migrations/user-service/` (the .NET
user-service bootstraps its own table, and Compose/Kubernetes do not mount that folder), but a deployment may have
applied it by hand with Flyway, and editing it would change its checksum and fail `flyway validate` there, so it is
left untouched. Do not apply it to new environments; seed accounts through the accounts API or
`database/seeds/accounts-demo-seed.sql` instead. For a local demo, `scripts/demo/sample-customers.sh` adds customers
whose balances, postings and journals agree; it checks that before it commits. Deleting the file is safe only where it was never applied by
Flyway, or together with `ignoreMigrationPatterns: "*:missing"` where it was. If it runs after V7, those accounts
show up as drift and are fixed with the repair endpoint. `database/seeds/accounts-demo-seed.sql` includes the same
conversion pattern (in one transaction, idempotent) for the accounts it loads.

## Reconciliation

`LedgerReconciliation.check()` compares, for every account, `accounts.balance` against the sum of its customer
journal lines (credits minus debits), and checks that debits equal credits per currency across the whole journal.
It is a single SQL statement per check, so it reads one consistent snapshot while movements commit.
`check(false)` is the incremental form: each account starts from its latest end-of-day snapshot (itself derived
from the journal) and adds only journal lines of later business dates; the trial balance covers entries after the
newest snapshot. Accounts without a snapshot are summed in full. Damage to history older than the snapshot is
only visible to a full check, which the schedule runs every `full-every`-th time.

- Admin endpoint: `GET /api/v1/admin/ledger/reconciliation?full=true|false` (ROLE_ADMIN, default full) returns
  drifting accounts (first 100), the total drift count and any trial-balance break.
- Metrics (Micrometer, exported with the rest of the service metrics):
  `ledger.reconciliation.drift.accounts`, `ledger.reconciliation.trial_balance.breaks`,
  `ledger.reconciliation.last.run.epoch.seconds`. Alert on the first two being above zero. The gauges only
  move when a check runs.
- Scheduled check: `ledger.reconciliation.enabled=true` (env `LEDGER_RECONCILIATION_ENABLED`), every
  `ledger.reconciliation.interval` (default `PT15M`), with a full run every `ledger.reconciliation.full-every`
  runs (default 96, about daily). A single-row lease (`reconciliation_lease`) lets one replica run per interval;
  the others skip. Drift is logged at ERROR with the first ten accounts.

## Business date and cutoff

The business day ends at `ledger.eod.cutoff-time` (default 23:00) in `ledger.eod.zone`. An entry posted at or
after the cutoff, or on a weekend or holiday, belongs to the next business day: `journal_entries.business_date` is
stamped with that open business date when it is written. The balance of an account at the close of date D is the
sum of its journal lines with `business_date <= D`, not the current `accounts.balance`.

Consequences for the batch:

- Closing D is refused with 409 before `cutoff(D)` has passed (the cutoff is compared with
  `created_at < cutoff(D)` in the EOD zone for account eligibility).
- Interest accrues on the journal balance as of the cutoff, so a catch-up run for an old date uses that date's
  balance, not today's. Month-end interest and the fee are posted with the next business day as their date, so they
  are not part of D's own closing balance.
- The snapshot stores that same derived balance.

## End-of-day batch

Closes one business date. Trigger it with:

- `POST /api/v1/admin/ledger/eod/close?businessDate=2026-01-30` (ROLE_ADMIN). Without `businessDate` it closes
  every open business day up to the latest closable one (catch-up), oldest first. Returns the runs;
  `alreadyCompleted: true` marks a no-op. `GET /api/v1/admin/ledger/eod/runs/{date}` reads a run. Responses: 409
  if another worker holds the date or the date is before its cutoff, 422 for a weekend or holiday, 400 for an unparseable date.
- The cron job: `ledger.eod.enabled=true` (env `LEDGER_EOD_ENABLED`, default **false**; always off in tests),
  `ledger.eod.cron` (default `0 30 23 * * *`) in `ledger.eod.zone` (default UTC). It calls the same catch-up.
  Replicas may all run it: the per-date claim lets exactly one work.

Close dates in order. Closing an earlier date after a later one posts interest dated between existing snapshots,
which the incremental reconciliation cannot see; a full check still can.

### What a close does, per account

1. **Accrue**: any non-closed account with a positive balance at the cutoff and a configured rate gets one row in
   `interest_accruals` with `principal * annual_rate * days / 365`, the **ACT/365 Fixed** day count (actual days,
   365-day year, also in leap years), rounded HALF_EVEN to 8 decimal places. `days` is the number of calendar
   days the close covers: from the business date up to the next business day, so a Friday close covers three days
   and a holiday Monday adds one. Frozen and inactive accounts still accrue, so interest is not silently lost; a
   closed account does not.
2. **Post interest at month end.** On the last business day of the month the unposted accruals plus the carried
   residue are summed, rounded **DOWN** to the currency's smallest unit (`Currency.getDefaultFractionDigits`) and
   credited as one `INTEREST` journal (compounding monthly). The remainder is stored in `interest_carry` and
   added to the next posting, so nothing is rounded away. Accruals are marked with the entry id. Below one unit
   the accruals stay unposted and roll over. Accruals for the days after the last business day of a month (a
   weekend spanning two months) belong to the month-end close that covers them. Interest already accrued is paid
   to a frozen account too.
3. **Monthly maintenance fee** (ACTIVE accounts, same day): the configured fee per account type, charged once per
   calendar month, never more than `balance - held funds`. Any shortfall is recorded in `fee_arrears` (account,
   period, fee, charged, shortfall). It is not collected later; an operator decides whether to waive or charge it.
4. **Snapshot**: `account_eod_snapshots(account_id, business_date)` with type, status, currency, the balance at
   the cutoff and held funds. All accounts created before the cutoff are snapshotted, whatever their status.

Closed accounts earn and pay nothing. Closing an account is blocked (409) while it holds postable accrued
interest (at least one currency unit including the carry), so it cannot be stranded; a sub-unit remainder is
forfeited at closure.

**Accrual payable.** The batch does not post accruals to an `ACCRUED_INTEREST_PAYABLE` account. The journal is
two decimals and the accrual rows eight, so a daily journal would need rounding rules that differ from the monthly
posting and would put fractions of a cent into the trial balance. Accruals are therefore a sub-ledger
(`interest_accruals`) until month end; the expense is recognised when paid. Revisit if accrual-basis reporting is
needed.

### Failures, idempotency and restart

- `eod_runs(business_date)` holds `RUNNING | COMPLETED | COMPLETED_WITH_EXCEPTIONS | FAILED`, a claim token and
  a lease (`ledger.eod.lease-seconds`, default 300, renewed after each batch of 200 accounts).
- Each account is processed in its own transaction. An account that fails is recorded in `eod_exceptions`
  (account, step, message) and the run carries on. A run with any exception ends `COMPLETED_WITH_EXCEPTIONS`; it
  counts as closed, so catch-up moves on to the next date. Retrying the date resumes only what is missing.
  An infrastructure failure outside the per-account work leaves the run `FAILED`.
- A `COMPLETED` date is a no-op. A `FAILED` run, or a `RUNNING` run whose lease expired (the worker died), is
  claimed by the next caller and resumed. A live lease gives 409.
- Resuming walks all accounts again; every step is guarded by a natural key: accrual and snapshot primary keys,
  deterministic posting operation ids (interest per account and date, fee per account and month) over the unique
  `(account_id, operation_id)` on `account_postings` and unique `(operation_id, source)` on `journal_entries`.
  Repeating an account never double-posts.

### Configuration

`ledger.eod.*` (see `application.yml`; interest and fee maps are keyed by account type):

| Property | Default | Meaning |
|---|---|---|
| `enabled` | `false` | Run the cron. The admin endpoint always works. |
| `cron`, `zone` | `0 30 23 * * *`, `UTC` | Schedule and the time zone that defines "today". |
| `cutoff-time` | `23:00` | End of the business day in `zone` (env `LEDGER_EOD_CUTOFF_TIME`). Keep the cron after it. |
| `weekend` | `SATURDAY,SUNDAY` | Non-business weekdays. |
| `holidays` | none | Extra non-business dates (`2026-12-25,2026-12-28`; env `LEDGER_EOD_HOLIDAYS`). |
| `interest-rates` | `SAVINGS: 0.0250`, `INVESTMENT: 0.0100` | Annual rate as a decimal. Missing types earn nothing. |
| `monthly-fees` | `CHECKING: 0.00` | Fee in account currency units. Zero or missing means no fee. |
| `lease-seconds` | `300` | Time before another worker may take over a run. |

`GET /api/v1/accounts/products` reads these same maps. The rate and fee a customer sees are the ones the batch posts.

## Tests

- Unit: `InterestCalculatorTest` (ACT/365F, HALF_EVEN and DOWN, scale), `BusinessCalendarTest` (cutoff, open
  business date, latest closable), `JournalDraftTest`.
- H2 (always run): `GeneralLedgerIntegrationTest` (every path's journal, drift detection, reversal rules, repair,
  lease, incremental reconciliation, close blocked by accruals), `EodServiceTest` (accrual, month end, carry, fee cap
  and arrears, exceptions, idempotent rerun, crash and resume, lease), `EodCatchUpTest` (catch-up with movements
  between days), `LedgerAdminControllerTest` (roles, errors). H2 has no triggers, so the schema mirror
  `src/test/resources/general-ledger-h2.sql` carries the same tables and CHECKs but not the trigger functions;
  keep it in step with V7. Trigger behaviour is covered by the Postgres tests below.
- Postgres (set `MICROSVC_ACCOUNTS_POSTGRES_URL`; CI runs these in the env-gated Postgres step):
  `GeneralLedgerPostgresTest` (balance, same-transaction and append-only triggers, the gl_code CHECK, reversal,
  repair, EOD SQL with a pinned clock), `GeneralLedgerMigrationPostgresTest` (V6 to V7 upgrade) and
  `CrossCurrencyPostgresTest` (V8 posting, per-currency balance trigger, per-currency trial balance, idempotency).
- H2: `CrossCurrencySettlementTest` (cross-currency reserve/commit/compensate, validation, replay).

## Known limits

- The admin endpoints are defined in `contracts/openapi/accounts.yaml` (tag `ledger-admin`; the controller
  implements the generated `LedgerAdminApi`, and amounts are exact decimal strings). The gateway routes
  `/api/v1/admin/ledger/**` to accounts-service on the accounts route; it checks the JWT and accounts-service
  enforces ROLE_ADMIN. A long EOD catch-up can exceed the accounts route timeout; it keeps running server-side
  and `GET .../eod/runs/{date}` shows the outcome.
- Multi-currency journals are balanced per currency. Cross-currency movements post through `FX_POSITION_BOUGHT` and
  `FX_POSITION_SOLD`; per currency, their net is the bank's open FX position. The GL does not revalue it and does not
  book the spread as income separately (it sits in the position). Currencies with three decimals (KWD) are not
  supported by the 2-decimal journal column.
- `account_postings.balance_after` before V7 is not backfilled into journals.
- Closing dates out of order is not supported by the incremental reconciliation (see above).

## Cross-currency movements

`MovementRequest` carries optional `debit_currency`, `credit_amount`, `credit_currency`, `fx_rate` and `fx_quote_id`
(`amount` stays the debit leg). They are all set or all unset, are part of the HMAC canonical string and are stored
on the reservation (V8; V9 validates the extended `gl_code` CHECK in its own transaction), so a replay, commit or compensate uses exactly what was reserved. The ledger rejects a
movement whose currencies do not match the accounts, whose amounts do not fit the currency scale, or whose
`credit_amount` is not exactly `amount * fx_rate` rounded DOWN to the credit currency's minor unit (no tolerance; the bank's favour, so a round trip cannot gain). A credit that rounds to zero is refused as `FX_AMOUNT_TOO_SMALL`. Held funds on the
source are checked in the source currency, and an operation id is idempotent as for same-currency movements.
