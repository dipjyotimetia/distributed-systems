# Banking integration tests

Run the deterministic journeys from the repository root.

```sh
make test-integration-temporal
```

The command requires Docker Compose 2.24.4 or newer, Go 1.27.4 or newer, and
Python 3. Each scenario gets a fresh Compose project, a synthetic identity,
and a unique Temporal task queue. The harness runs the Temporal workflows,
replays their histories in memory, and writes one JSON report per scenario
to `temporal/results/<project>-<scenario>.json`. Set `MICROSVC_REPORT` to
choose another base path; the scenario name is appended to it. The reports record execution, replay and cleanup
verdicts, and successful boundary assertions.

Use `MICROSVC_BROWSER=1` to run the real-stack Chromium check in the identity
scenario. Install it once with `cd frontend && npm ci && npx playwright install chromium`.
The PR workflow installs Chromium and enables the check. To run just the
extended notification recovery scenario, use
`MICROSVC_SCENARIO=consumer-recovery make test-integration-temporal`. Every
orchestrated run, including pull request runs, already includes this scenario.

## Follow a transfer

1. Run `make test-integration-temporal-ui` and open the exact history URL
   printed for the transfer run.
2. Find the frontend transfer submission in `SubmitTransfer`. The scenario
   starts with USD 100 and USD 20. The ledger records a completed USD 25
   transfer, leaving USD 75 and USD 45.
3. Find the commit checkpoint and resume signal. The replacement worker
   completes the same run. The harness confirms its identity from the
   completion event and replays the history with the Go SDK.
4. Find the broker, database and delivery checks. The Kafka probe reports
   the partition and offset. The MongoDB probe checks the transfer document
   directly. The fixture checks each of Slack, SendGrid and Twilio for one
   matching delivery and records its HTTP status.

The recovery scenario stops the consumer before publishing the transfer,
starts it and waits for its offset to commit, then restarts the broker and
verifies its committed offset. It restarts the consumer and redelivers the
original record, using the same key and value bytes, as a duplicate. It checks that the document remains unique.
SendGrid and Twilio each receive one request. The fixture fails the first Slack
request with HTTP 503, so Slack receives two requests, the 503 and a retry that
returns HTTP 202. Delivery is best-effort if a crash interrupts the fan-out
after persistence.

The notification service verifies its MongoDB unique index on startup.
Existing collections with repeated transaction ID and status pairs require
deduplication before rollout.

See the [coverage matrix](../../docs/banking-journey-coverage.md) for the
route-by-route assertions. Run `go test ./...` under `temporal/` for focused
harness tests.

## Account movement recovery

The accounts service holds the affected accounts in ascending ID order and
records the operation ID and original balances. The transactions service
commits its ledger entry and movement decision in one PostgreSQL transaction.
Only a committed decision can settle the reservation. Settlement updates
both balances in one database transaction. Compensation releases the hold
and prevents a late reserve request from reopening it.

The transactions service reconciles unresolved decisions periodically and
before a new movement on the affected accounts. An ambiguous response can
return HTTP 503. A new request creates a new operation, so callers should
check the ledger before resubmitting an ambiguous movement.

Apply both services' migrations before enabling the new movement flow.
Accounts, transactions, and cards must all use the same `MOVEMENT_SECRET`.
It is required and is separate from `JWT_SECRET`; there is no fallback to
the JWT key.

## Disputes and statement worker recovery

Install the frontend Playwright dependencies and Chromium, then run both
browser journeys in a fresh Compose project.

```bash
MICROSVC_SCENARIO=disputes make test-integration-temporal
```

The dispute journey checks evidence collection across worker replacement,
escalation, and resolution without ledger changes. The statement journey
checks queued export recovery, authenticated download, and the synchronous
export. It also verifies that the replacement worker completes expiry and
that the download returns HTTP 410 afterward.

After the browser journeys and the shared smoke test, the scenario inspects
the disputes Temporal server with `docker exec ... temporal workflow list` and
`workflow show`, and the dispute rows with `psql`
(`TestDisputesTemporalEvidence`). It requires exactly one completed
`investigateDisputeV1` workflow (`dispute-<case>` on `disputes-escalation`)
whose case is `RESOLVED`. That workflow must have received `caseChangedV1`
signals, fired its escalation timer, run the advance activity at least twice,
and been served by more than one worker identity. The smoke test's open
dispute must still be running. Every `statement-<job>` workflow on
`accounts-statement-exports` must be running or completed, and at least one
must have completed after its expiry timer fired. The observed workflows are
written to the `temporal_evidence` field of the report; the report is
`workflow_passed: false` unless all of this holds.

## Gateway edge checks

The `identity` scenario ends with three checks that talk to the API gateway
directly (`MICROSVC_GATEWAY`) and, where noted, to the frontend proxy:

- Authentication: missing, non-Bearer, opaque, unsigned (`alg: none`),
  tampered, wrongly signed and expired tokens each return an empty 401 on the
  accounts route, and a crafted path that merely contains a public endpoint
  stays protected. Movements routes return `{"code":"UNAUTHENTICATED"}` on the
  gateway and the frontend. Valid tokens, including one the harness signs
  itself, are accepted. The harness signs with the gateway's development key
  (`JWT_SECRET` in `docker-compose.yml`); set `MICROSVC_JWT_SECRET` if the
  stack uses another key.
- Identity: a spoofed `X-User-Id` (single, repeated, or without a token)
  cannot read another user's account. The foreign account stays an empty 404
  and the header alone returns 401, because the gateway overwrites the header
  from the JWT.
- Rate limit: 60 concurrent reads of `/api/v1/accounts`, each with a different
  spoofed `X-User-Id`, must produce at least one 429 that advertises the
  configured limit (replenish 10 per second, burst 20), no 5xx, and recovered
  reads once the bucket refills. The accounts route is used because the
  user-service route has no rate limiter.

## Movement lifecycle events

The `ledger` scenario submits four movements through `/api/v1/movements` on
two extra accounts (a deposit, a withdrawal and a transfer that post, and a
withdrawal that the ledger rejects for insufficient funds), replays one
`Idempotency-Key`, then reads the `movement-lifecycle-v1` topic through the
Schema Registry. Only this flow produces lifecycle events; the legacy
deposit, withdraw and create endpoints publish to `transaction-events`. The
check requires exactly eight events: a `PENDING` event per movement, then
`POSTED` or `REJECTED`. Each has a distinct event ID derived from the movement
ID and status, the expected account IDs and amount, a timestamp ending in `Z`,
and is published after the movement's `PENDING` event. The replayed key must
add no event.

## Statement jobs and KYC cards scenarios

Both scenarios run without a browser. Each one uses the shared Compose
project like the other scenarios, or run one alone with
`MICROSVC_SCENARIO=statement-jobs make test-integration-temporal` or
`MICROSVC_SCENARIO=kyc-cards make test-integration-temporal`.

The `statement-jobs` scenario adds the statement worker through
`temporal/stack/statements.compose.yml`, which keeps a finished job
downloadable for ten minutes. It deposits into a new account, asks for a
period statement through `POST /api/v2/accounts/{id}/statement-jobs` with the
posting coverage start and the service's own clock as the period, and polls
for READY with a bounded wait. The download must list the opening entry and
the deposit, match the ledger entry, and close at the exact posted balance.
A second customer gets HTTP 404 on the job status, the download and job
creation, and an anonymous caller gets HTTP 401. The scenario then stops the
statement worker and queues a second job. That job must stay QUEUED, with
HTTP 409 on download, until the worker starts again. It then reaches READY with
the same document contents. The harness reaches the worker through
`MICROSVC_STATEMENT_WORKER_CONTAINER`, which `run.sh` exports.

The `kyc-cards` scenario adds `kyc-service`, `kyc-worker` and `cards-service`.
It calls the frontend KYC and cards routes, which call both services over
gRPC with the caller's `Authorization` header. The frontend returns HTTP 401,
403 and 400 for Unauthenticated, PermissionDenied and InvalidArgument and HTTP
502 for every other code, so the harness identifies FailedPrecondition by the
service message. The scenario checks these outcomes:

- IssueCard is refused with PermissionDenied before an application and while a
  `REVIEW` case is pending, and the case waits in the operator queue.
- An operator's Decide approves the case and GetStatus reaches APPROVED. A
  customer cannot decide, and cannot list the queue.
- IssueCard then succeeds on an owned account and is refused on another
  customer's account. ListCards returns the card to its owner only.
- Authorize approves a USD 10 purchase and debits the account. Repeating the
  request with the same idempotency key, amount and merchant returns the stored
  authorization. Reusing the key for a different amount or merchant returns
  FailedPrecondition, and a missing key returns InvalidArgument. A `DECLINE`
  merchant is declined and does not move funds.
- A second customer who applies with a `REJECT` reference ends REJECTED and
  cannot get a card. Deciding an already decided case returns
  FailedPrecondition.
- An application with a document number arrives while the KYC worker is stopped.
  It stays PENDING and out of the operator queue, and reaches APPROVED without an
  operator once the worker is back.
- A `PEP-REVIEW` reference needs two operators. After the first approval the
  customer still sees PENDING and the same operator is refused; the second
  operator's approval is final.

After the workflow, the scenario loads `database/seeds/sample-customers.sql` and
runs `sample-customers.py`, which signs in as each sample customer, reads their
accounts, cards, payees and data sharing back through the frontend and makes one
transfer. `openbanking-service` runs in this scenario only for that check.

Operators are identified by user ID. The scenario's
`temporal/stack/kyc.compose.yml` sets `KYC_OPERATOR_IDS` to `1,2` (override it
with `MICROSVC_KYC_OPERATOR_IDS`) and `SIM_USER_COUNT` to `0`, so the first two
registrations in the fresh database are IDs 1 and 2. The workflow registers both
operators before any customer, and `AssertKYCOperator` fails with a message
naming `KYC_OPERATOR_IDS` if the operator is not allowlisted. A scenario that
registers users in another order must set the IDs itself.

## Simulated journeys on the full stack

`make test-integration-simulation` starts the default stack with every worker, gives two seeded
customers the staff role, and runs the simulator's `check -strict`
([simulation-client](../../simulation-client/README.md)). A journey that fails, or that
leaves a part out, fails the run. It then lists the workflows in Temporal and fails if one of the
AI workflows or the KYC review never completed, or if any workflow failed
(`temporal/verify-simulation-workflows.py`). The AI provider is the fixture one, so no model is called.

This is where the AI workflows, dispute withdrawal and second approval, scheduled payments, credit
card repayment and data-sharing revocation run against real services. It is a separate job of the
**Temporal integration** workflow.

## Outbound payment acceptance

Run `make test-integration-payments` on a Docker host with space for the test images and volumes.
The runner uses an isolated Compose project and synthetic providers. It
checks browser submission, a hold through clearing acceptance, final debit,
one notification, clearing rejection, missing replies, access controls, and
one matching reconciliation result after replaying the independent
settlement file. The settlement object fixture is part of the automated
test stack.

The same browser suite can target a local Kubernetes deployment with the
payments overlays and provider fixtures. Set `MICROSVC_FRONTEND`,
`MICROSVC_GATEWAY`, and `MICROSVC_NOTIFICATIONS` to the local test
port-forwards. Configure a 20-second settlement delay and a 50-second
reply timeout for the acceptance observation window.

```sh
cd frontend
MICROSVC_PAYMENTS=1 npm run test:e2e:real-backend -- payments.real-backend.spec.ts --workers=1
```

The Compose runner also finishes by restoring paired database backups and reconciling
them (`verify-financial-restore.sh`). The legacy ledger audit fails the run
when it finds an amount mismatch or a completed transaction without an exact
decision. The Kind runner does not run this restore check. The script depends
on Compose project labels, `docker exec` into the database and broker
containers, and a disposable PostgreSQL container started from the same image.
The Kind deployment uses StatefulSet pods with different database users and
no quiesce step, so the check needs its own pod-based implementation.

The Compose runner also pauses MQ while replacing the payments worker,
pauses Redpanda during a separate payment, and uses disposable PostgreSQL
triggers to reject acknowledgement writes after MQ or Kafka has accepted
a message. Each case verifies one booked debit, one settled transition,
and one customer notification after recovery.

Both runners then give two payments contradictory clearing evidence, which puts them in review
with their money still held. An operator confirms the settlement of one, which books the debit,
and the rejection of the other, which releases the hold.

For an isolated Kind run, use `make test-integration-payments-kind`. This runner uses checkout-built images and the same
browser, settlement-file, MQ backout, and broker recovery assertions. The
**Hybrid payments acceptance** workflow runs both environments on pull
requests that touch payments paths, weekly, and on manual dispatch.

The payments Gradle tests also support focused checks on disposable services
(CI runs the Kafka, Temporal and Artemis ones in the `test-payments-distributed`
job of `ci.yml`; `MqClearingRecoveryTest` runs inside `run-payments.sh`).
Set `PAYMENTS_TEST_TEMPORAL_ADDRESS` for workflow replacement,
`PAYMENTS_TEST_KAFKA_BROKERS` and a dedicated `PAYMENTS_KAFKA_TEST_DB_URL`
for Kafka acknowledgement replay, and `PAYMENTS_TEST_CLEARING_DB_URL`
for the clearing cutoff and export retry. These database checks use the
test credentials from `PAYMENTS_DB_USER` and `PAYMENTS_DB_PASSWORD`.
Use a fresh clearing database and a Kafka test database with no pending
outbox entries. The full acceptance suites exercise the broker boundaries
together.
