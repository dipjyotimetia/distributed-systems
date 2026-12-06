# Performance tests (Grafana k6)

A TypeScript k6 suite that drives the banking stack through the gateway (`:8080`) and
asserts both latency and money correctness. It runs from the pinned `grafana/k6` Docker
image, so nothing needs installing.

`simulation-client/` only generates traffic: it asserts nothing, retries failures away and
sends no `Idempotency-Key` on money movements. This suite does the opposite: every request is
measured, nothing is retried inside the measured path, every movement carries a uuid
`Idempotency-Key`, and a failed invariant fails the run.

| Item | Value |
|---|---|
| Tool | k6 `2.4.0` (latest stable at the time of writing; k6 runs `.ts` natively, no build step) |
| Image | `grafana/k6:2.4.0@sha256:d41bb79cd8de5a7ad619b53570e3712633e8bff0937010a5c6c57a4747e7a276` (multi-arch index digest) |
| Modules | `k6`, `k6/http`, `k6/metrics`, `k6/execution` only (all stable) |
| Pin | `K6_VERSION` / `K6_DIGEST` in the root `Makefile`. `scripts/ci/check-docker-image-tags.py` tracks the tag. |

## Quick start

```bash
make perf-stack-up      # Compose services + the performance overlay (see "The stack" below)
make perf-smoke         # about a minute; exit code 99 means a threshold failed
make perf-load          # ramping-arrival-rate, about 5 minutes
make perf-stress        # stepped arrival rate, about 8 minutes plus the drain
make perf-statements    # Temporal statement jobs (needs statement-worker)
make perf-slo           # SLO journeys, 30 s (PROFILE=load for ramp/hold/ramp-down)
make perf-stack-down
```

Each target writes `tests/performance/k6/results/<scenario>-summary.json` (gitignored; k6's
`--summary-export`, with the `setup_data` section that holds the test users' bearer tokens
stripped).

Tune any run with environment variables, on the make command line or exported:

```bash
make perf-load RATE=30 HOLD=10m USERS=60 MAX_VUS=60
make perf-smoke READ_P95_MS=200
make perf-stress STEP_RATES=10,20,40,80 STEP_SECONDS=90
```

| Variable | Default | Meaning |
|---|---|---|
| `BASE_URL` | `http://localhost:8080` (macOS make: `http://host.docker.internal:8080`) | Gateway |
| `PROMETHEUS_URL` | `http://localhost:9090` (macOS make: `http://host.docker.internal:9090`) | Backlog assertions. Set it empty to skip them. |
| `REQUIRE_PROMETHEUS` | `true` | When `false`, an unreachable Prometheus warns instead of failing |
| `CURRENCY` | `USD` | Account and movement currency (see "Currency") |
| `SEED_AMOUNT` | `500.00` | Seed deposit per account. Fraud denies deposits over 1000. |
| `USERS` | scenario default | Users to provision in `setup()` |
| `VUS`, `DURATION` | `2`, `1m` | smoke. `VUS` is also the statement-jobs peak (default 5). |
| `RATE`, `RAMP_UP`, `HOLD`, `RAMP_DOWN` | `20`, `1m`, `3m`, `30s` | load: peak iterations/s and stage lengths. `RAMP_UP` and `HOLD` also set the statement-jobs stages. |
| `PRE_VUS`, `MAX_VUS` | `20`, `40` | load/stress VU pool. `USERS` must be at least `MAX_VUS`. |
| `STEP_RATES`, `STEP_SECONDS` | `10,20,30,45,60,80`, `60` | stress steps (iterations/s, seconds per step) |
| `POLL_OUTCOME`, `POLL_TIMEOUT_MS`, `POLL_INTERVAL_MS` | `true`, `10000`, `300` | Whether load/stress poll each movement to its outcome |
| `DRAIN_TIMEOUT_S` | `120` | Teardown budget for the backlog to drain (stress uses at least 600) |
| `MAX_OLDEST_SECONDS` | `120` | Limit for the two backlog gauges |
| `READ_P95_MS`, `SUBMIT_P95_MS`, `POSTED_P95_MS`, `STATEMENT_READY_P95_MS`, `STATEMENT_CREATE_P95_MS`, `STATEMENT_DOWNLOAD_P95_MS` | see below | Latency thresholds |
| `PROFILE`, `LOGIN_RATE`, `TOKEN_TTL_MS` | `smoke`, `1`, `600000` | slo: profile, login iterations/s, per-VU token reuse |
| `SLO_LOGIN_P95_MS`, `SLO_READ_P95_MS`, `SLO_TRANSFER_P95_MS`, `SLO_STATEMENT_P95_MS`, `SLO_ERROR_RATE` | `1500`, `500`, `1500`, `5000`, `0.01` | slo: thresholds mirroring `docs/slos.md` |
| `PACE_MS`, `THINK_SECONDS` | `150`, `0.5` | Constant-VU scenarios: minimum gap between a VU's requests, and think time |
| `PERF_K6_ARGS`, `PERF_DOCKER_NETWORK`, `PERF_SERVICES` | | Make only: extra k6 flags, run on a Compose network, services for `perf-stack-up` |

## The stack

Use the default Compose stack **plus `compose.perf.yml`** (`make perf-stack-up` does this):

```bash
docker compose -f docker-compose.yml -f tests/performance/k6/compose.perf.yml up -d --build \
  user-service accounts-service transactions-service fraud-service api-gateway provider-fixtures prometheus grafana
```

The overlay exists because the default stack cannot be measured as is. These findings come from
the code, not from guesswork:

1. **Transfers need a compliance provider.** The movement worker calls `POST /searches` on
   `PAYMENT_COMPLY_BASE_URL` for every `TRANSFER`
   (`PaymentComplianceService.verifyTransferCompliance`). The default stack leaves that at
   `api.complyadvantage.com` with a dummy key, so transfers stay `PENDING` with reason
   `SCREENING_UNAVAILABLE` and retry every 30 s. Deposits and withdrawals skip compliance. The overlay
   adds the `provider-fixtures` server from `tests/integration/temporal/` and points the
   service at it.
2. **`transactions-service` injects errors by default.** `ErrorSpikeFilter` is enabled unless
   `ERROR_SPIKE_ENABLED=false`, and at minutes `:10`-`:11` and `:40`-`:41` of every hour it
   answers 30% of requests with 503. A run that overlaps those minutes measures the injected
   errors, and the gateway circuit breaker may open. The overlay turns it off (the Temporal
   integration stack does the same).
3. **Outbound limits cap each customer at 20 debits per 10 minutes.** The standard tier's
   `velocity-count` (`transactions.limits`, see `docs/limits-and-fx.md`) applies to every
   withdrawal and transfer. Every scenario exceeds it: smoke makes two per iteration, so a user
   reaches the cap after about ten iterations. Every later debit is then `REJECTED` with
   `LIMIT_EXCEEDED` and fails the "reaches POSTED" checks. The overlay sets
   `TRANSACTIONS_LIMITS_TIERS_STANDARD_VELOCITYCOUNT` out of reach. Limits stay enabled, so
   every debit still takes the customer's limit row lock and records usage, and the suite
   measures that cost. The daily and per-transaction limits are unchanged; the perf amounts
   are far below them.

`setup()` runs one transfer in each direction before any load and stops with an explanation if
it does not post, so a stack without the overlay fails fast instead of timing out thousands of
movements. It cannot detect the error spike, so for runs on a stack without the overlay, avoid
those minutes.

`statement-jobs.ts` also needs the `statement-worker` service (and `disputes-temporal`, its
Temporal server): `make perf-stack-up PERF_SERVICES="user-service accounts-service transactions-service fraud-service api-gateway provider-fixtures prometheus grafana statement-worker"`.

## Scenarios

All scenarios provision their own users in `setup()` (register, login, two accounts, a seed
deposit on each account, then verify the seeded balances), so every run starts from known
numbers.

### `smoke.ts`: the scheduled smoke gate (weekly `performance.yml`, not a PR check)

1-2 constant VUs for about a minute. Not a load test: it proves the money path works end to end
and the latency thresholds hold at idle. Each VU owns one user exclusively, so it can track the
expected balances itself:

- every iteration reads (v1 balance, v2 balances, recent, summary), deposits into account A,
  transfers A to B, withdraws from A, and then asserts the exact `postedBalance` of both accounts
  and zero held funds;
- idempotency: the same key and intent returns the same movement id; the same key with a different
  amount returns `409 IDEMPOTENCY_KEY_REUSED`;
- contract probes with intended 4xx statuses: unknown movement id (404), missing
  `Idempotency-Key` (400), no token (401);
- teardown reconciles the ledger and checks the Prometheus backlog (see below).

### `load.ts`: steady load

`ramping-arrival-rate` (open model) to `RATE` iterations/s, held, then ramped down.
Mix, chosen per iteration:

| Share | Iteration |
|---|---|
| 60% | One read: v1 balance, v2 balances, `/transactions/recent` or `/transactions/summary` |
| 30% | One `TRANSFER` between the user's own two accounts, polled to its outcome (`movement_posted_ms`) |
| 10% | Idempotent replay: submit a transfer, resend the same key and intent (same id must come back), then resend the key with a different amount (409 expected) |

It measures read and submit latency, the accept-to-POSTED time, and whether the system keeps up
with the arrival rate (`dropped_iterations`). Arrival-rate means k6 keeps starting iterations at
the target rate however slowly the system answers, so slowness appears as latency or as dropped
iterations, never as quietly reduced load.

Sizing: 40% of iterations create a movement (30% plus the replay iterations' originals). Movements
post through a single worker that runs about 20 steps per 0.5 s tick (`CustomerMovements`:
`@Scheduled(fixedDelay 500)`, up to 20 `processNext` per run, three steps per movement), which is
an upper bound of roughly 13 movements/s per replica. The default `RATE=20` creates about 8
movements/s, under it. Raising `RATE` past about 30 deliberately queues movements.

### `stress.ts`: find where it bends

The same mix with the arrival rate stepped up through `STEP_RATES` (default 10, 20, 30, 45, 60, 80
iterations/s, 60 s per step, a 10 s ramp into each step). Each request carries a `step` tag, and
every step has an always-passing threshold, so k6 reports per-step sub-metrics:

```
http_req_duration{op:read,step:N}   http_req_duration{op:movement_submit,step:N}
http_req_failed{step:N}             movement_posted_ms{step:N}   movement_poll_timeouts{step:N}
```

Read them in the console summary or in `results/stress-summary.json` and find the first step
where they cross the limits in the table below. Expected order of failure: `movement_posted_ms`
grows first (the submit stays fast because a 202 is durable and posting is asynchronous), then
`movement_poll_timeouts` and the pending-age gauge, then `dropped_iterations`, then read latency
and errors. The pass/fail thresholds are deliberately loose (stress is meant to find a limit), but
the money invariants and the backlog drain are enforced in full: an overloaded system must still be
correct. `http_req_failed` above 50% aborts the run.

`USERS` defaults to 120 here (and `MAX_VUS` to the same), so `setup()` takes a few minutes.

### `statement-jobs.ts`: Temporal throughput

`ramping-vus` (to `VUS`, default 5). Each iteration: `POST /api/v2/accounts/{id}/statement-jobs`
(starts the `statementExportV1` workflow on `accounts-statement-exports`), poll
`GET .../statement-jobs/{jobId}` until `READY`, then download. Custom metrics:

- `statement_job_ready_ms` (Trend): POST to `READY`, i.e. queue wait plus workflow execution plus
  polling granularity (`STATEMENT_POLL_MS`, 250 ms). This is the Temporal and worker number.
- `statement_jobs_ready` (Counter): throughput is its rate.
- `statement_jobs_failed` (Counter): jobs that ended `FAILED`, `EXPIRED` or timed out (`STATEMENT_TIMEOUT_MS`, 30 s, above the
  gateway's 25 s budget for downloads).

Choosing a valid period: the API answers 422 for a start before posting coverage or an end in the
future. `setup()` reads `postingCoverageStart` from `/api/v2/accounts/{id}/balances`, waits 2 s so
every seed posting is settled, then takes `end` as the server's `asOf` timestamp truncated to the
second minus 1 s. Both are UTC. The end is fixed in the past, so it cannot drift into the future
however long the test runs, and it uses the server clock, so a skewed Docker VM clock cannot
produce a 422. No movements run in this scenario, so every statement must close at exactly the seed
balance, and `opening + entries = closing` is checked on each download. `setup()` runs one job first
and fails with a pointer to `statement-worker` if it never reaches `READY`.

### `slo.ts`: SLO journeys and chaos traffic

One arrival-rate scenario per journey that `docs/slos.md` sets an objective for: `login`,
`account_read` (`GET /api/v1/accounts/{id}`), `transfer` (`POST /api/v1/transactions/transfer`,
every fifth accepted key replayed), `movement` (`POST /api/v1/movements`, every fifth key
replayed) and `statement_export` (`POST /api/v1/accounts/{id}/export-statement`). Thresholds
are per journey (`http_req_duration{op:...}`, `http_req_failed{op:...}`) and mirror the SLOs
with a margin; replays must return the original id (`idempotent_replay_matches`). `PROFILE=smoke`
(default) runs each journey for 30 s at a trickle; `PROFILE=load` ramps over `RAMP_UP`, holds
for `HOLD` and ramps down, and is the steady traffic for chaos experiments. Every transfer stays
inside one user's two accounts, so teardown requires conservation as in `load.ts`. VUs re-log in
after `TOKEN_TTL_MS` or on a 401, and teardown logs every user in again, so a long `HOLD`
outlives the 15-minute access tokens. Full description: `docs/load-testing.md`.

## Design decisions

### Users, rate limiting and VUs

The gateway's Redis limiter allows 10 req/s per user (burst 20), keyed by user, across all routes.
The suite must measure capacity, not throttling:

- **smoke / statement-jobs**: one user per VU, exclusively, with a minimum gap (`PACE_MS`) between
  that VU's requests.
- **load / stress**: arrival-rate VUs are interchangeable (k6 hands an iteration to the first
  idle VU), so tying a user to a VU would pile the whole rate onto the first VUs' users. Instead an
  iteration uses user `iterationInTest mod USERS`, with `USERS >= MAX_VUS`. Traffic spreads evenly
  and no user has more than one iteration in flight.
- Any `429` increments `rate_limited_responses`, which has a `count==0` threshold. If it trips,
  raise `USERS` or lower `RATE`.

### Correctness under load (teardown)

k6 hands `teardown()` only what `setup()` returned. VU state and metric values never reach it, so
teardown cannot count what the VUs did. The suite therefore never relies on a client-side tally.
Every check compares two independent server-side records, and the movement mix keeps the expected
result knowable:

1. **Ledger vs. recorded history.** accounts-service owns the balances; transactions-service owns
   the record of `COMPLETED` movements. For each user, posted balance A plus B must equal the sum of
   `COMPLETED` deposits minus `COMPLETED` withdrawals from `GET /api/v1/transactions?type=...&status=COMPLETED`.
   The seed deposits are in that sum, so this is "seed plus the net deposits and withdrawals that
   succeeded", read from the system of record, and it holds in every scenario, including smoke where
   deposits and withdrawals are sent.
2. **Conservation (load, stress, statement-jobs).** Movements there are `TRANSFER`s between a
   user's own two accounts only (`fromAccountId` and `toAccountId` are always that user's A and B).
   Money cannot enter or leave the pair, so the pair total must equal the seed exactly, whatever
   succeeded, was rejected, or is still pending. This is the "only transfers in load" option from the
   brief: it needs no knowledge of what any VU did, and it still detects a lost or duplicated
   posting on one side, because a transfer posts both balances in one database transaction.
3. **No leaks.** After the drain: `heldAmount` is `0.00`, `availableBalance == postedBalance`, and
   no balance is negative.
4. **Backlog.** `transactions_outbox_oldest_seconds` and
   `transactions_movements_oldest_pending_seconds` must each be at most `MAX_OLDEST_SECONDS` (120).

Movements post asynchronously, so teardown polls until every user reconciles or `DRAIN_TIMEOUT_S`
passes (the same budget again for Prometheus), then reports each remaining disagreement. Each one
adds to `correctness_violations`, which has a `count==0` threshold. Smoke additionally checks exact
balances inline (each VU is the only writer to its user, so it knows what the account holds after
each POSTED outcome).

Why not deposits and withdrawals in load: an unknown number of them would succeed, and VU memory
cannot be read back. Recording them in the movement description and re-reading would work but adds
traffic that is not the system under test. If you want that mix, history reconciliation (1) already
covers it; set `conserved: false` in the scenario's `teardown()` and add the movement types to
`lib/mix.ts`.

A replayed transfer that was wrongly applied twice would still conserve money, so replay
correctness is asserted in-band: the replay must return the original id (a check) and a changed
intent must return 409.

The metric names were verified against `config/money-movement-alerts.yml` and the Micrometer
meters in `CustomerMovements` (`transactions.movements.oldest.pending.seconds`) and
`TransactionEventOutbox` (`transactions.outbox.oldest.seconds`).

### Currency and amounts

Accounts default to `USD` (`AccountCreateRequest`, `Account`). The `AUD` in the API examples is
only mandatory for outbound payments (the payments overlay). A movement's `money.currency` must
equal the account's currency or it is refused `CURRENCY_MISMATCH`. The suite creates its accounts
with an explicit `currency` (`CURRENCY`, default `USD`) and uses the same value on every movement,
so it works with either.

Fraud denies amounts over 1000 and withdrawals over 500, so the seed is `500.00` per account and
movements are `0.50` to `5.00`. Amounts are carried as integer cents; `money.amount` is always a
string with two decimals.

### Idempotency-Key

`submitMovement()` generates a fresh `crypto.randomUUID()` for every submission and there is no way
to omit it. The only reuse is `replay()` and `conflict()`, which resend the key of an earlier
`Submitted` on purpose. (`smoke.ts` also sends one request without the header to prove the 400.)

### Intended 4xx and `http_req_failed`

Requests whose refusal is the expected result (409 key reuse, 404/400/401 probes) pass
`expectedStatuses`, so they are not counted as failed requests. Everything else, including 429 and
5xx, counts. One trap, found while validating the suite: passing `responseCallback: undefined`
makes k6 stop emitting `http_req_failed` for that request, which would blind the threshold, so
`lib/http.ts` only sets the callback when statuses are declared.

## Thresholds

**These are starting values to calibrate.** They are plausible guesses for the Compose stack on a
developer laptop or a CI runner, not measured SLOs. Run each scenario a few times on the target
hardware, look at the real numbers, then set the `*_MS` variables or edit `lib/config.ts` and
`lib/thresholds.ts`.

| Threshold | Value | Scenarios | Rationale |
|---|---|---|---|
| `http_req_failed` | `rate<0.01` (stress: `<0.10`, abort at `0.50`) | all | At most 1% genuine failures; intended 4xx are excluded |
| `checks` | `rate>0.99` (stress: `>0.90`) | all | Functional assertions hold under load |
| `http_req_duration{op:read}` | `p(95)<300` ms (stress: 2000) | smoke, load | Single indexed reads through the gateway (JWT, Redis limiter, circuit breaker) |
| `http_req_duration{op:movement_submit}` and `{op:movement_replay}` | `p(95)<800` ms (stress: 3000) | smoke, load | A durable insert; fraud, ledger and compliance are asynchronous, so a rise here means database or gateway trouble, not posting backlog |
| `movement_posted_ms` | `p(95)<5000` ms | smoke, load | Floor is the worker cadence (about 0.5-1.5 s); the headroom absorbs queueing. The first metric to bend as load rises. |
| `statement_job_ready_ms` | `p(95)<10000` ms | statements | Queue wait plus workflow execution. Matches the 10 s brief; well under the 25 s gateway budget for downloads |
| `http_req_duration{op:statement_create}`, `{op:statement_download}` | `p(95)<1000`, `<2000` ms | statements | Create only inserts the job row and starts the workflow; download returns stored JSON |
| `rate_limited_responses` | `count==0` | all | A 429 means throttling was measured |
| `dropped_iterations` | `count<10` | load | The arrival rate was not sustained |
| `correctness_violations` | `count==0` | all | Teardown reconciliation and backlog assertions |
| `statement_jobs_failed` | `count==0` | statements | |
| `http_req_duration{op:...}` per journey | p95 under 1500 ms (login, transfer, movement submit), 500 ms (account read), 5000 ms (statement export) | slo | `docs/slos.md` objectives with a margin (`SLO_*` variables) |
| `http_req_failed` overall and per journey | `rate<0.01` | slo | `SLO_ERROR_RATE` |
| `idempotent_replay_matches` | `rate==1` | slo | |

Setup, probe and teardown traffic is tagged with its own `op` values (`setup_*`, `probe`,
`teardown*`) so it never feeds the latency thresholds. It does count toward `http_req_failed`.

Gateway timeouts are 10 s (25 s for statements), so none of the latency limits above come close to
them. The gateway retries GET and HEAD twice on connect errors and 502/503/504, so a read that hit a
transient upstream failure shows up as extra latency rather than as a failed request. Writes are
never retried by the gateway, and this suite never retries inside the measured path.

## Viewing results

The existing dashboard `kubernetes/observability/dashboards/banking-app-perf.json` shows what the
services saw: gateway and per-service p50/p95 latency, throughput by service and endpoint, built
from `http_server_requests_seconds_*` that Prometheus already scrapes. It needs no k6 metrics, so
during a run just open it and watch the load arrive. Set the time range to the run.

Kubernetes provisions that dashboard. **Compose Grafana (`http://localhost:3001`, admin/admin) does
not**: `config/grafana/provisioning/dashboards/` holds only `banking-dashboard.json` (which also
has the outbox age panel). To get the perf dashboard into Compose Grafana, import it and re-point
its hardcoded datasource uid `prometheus` at the Compose Prometheus datasource:

```bash
uid=$(curl -fsS -u admin:admin http://localhost:3001/api/datasources/name/Prometheus | python3 -c 'import json,sys; print(json.load(sys.stdin)["uid"])')
python3 - "$uid" <<'PY' | curl -fsS -u admin:admin -H 'Content-Type: application/json' -d @- http://localhost:3001/api/dashboards/db
import json, sys
text = open("kubernetes/observability/dashboards/banking-app-perf.json").read().replace('"uid": "prometheus"', f'"uid": "{sys.argv[1]}"')
dashboard = json.loads(text)
dashboard["id"] = None
print(json.dumps({"dashboard": dashboard, "overwrite": True}))
PY
```

(This import was not run against a live Grafana while writing the suite. The same works through
Dashboards > New > Import if you replace the uid first.)

The k6 view of the run (including per-step sub-metrics for stress) is the console summary and
`results/<scenario>-summary.json`.

### Streaming k6 metrics to Prometheus (optional, not enabled by default)

k6 can push its own metrics (`k6_http_req_duration_p95` and so on) into Prometheus, which lets
Grafana overlay client-side latency on the service-side panels:

```bash
K6_PROMETHEUS_RW_SERVER_URL=http://host.docker.internal:9090/api/v1/write \
K6_PROMETHEUS_RW_TREND_STATS='p(95),p(99),avg,max' \
make perf-smoke PERF_K6_ARGS='--out experimental-prometheus-rw'
```

**This does not work against the Compose Prometheus as shipped.** `prometheus` in
`docker-compose.yml` has no `command`, so the remote-write receiver is off and
`/api/v1/write` is rejected. What it needs is Prometheus started with
`--web.enable-remote-write-receiver`, for example a Compose override such as:

```yaml
services:
  prometheus:
    command:
      - --config.file=/etc/prometheus/prometheus.yml
      - --storage.tsdb.path=/prometheus
      - --web.enable-remote-write-receiver
```

That override has not been tried here. Also note that k6 2.4.0 prints a deprecation warning for
`experimental-prometheus-rw` ("planned for removal in k6 v3") and recommends `-o opentelemetry`.
The Compose OpenTelemetry collector (`config/otel-collector.yaml`) only has a traces pipeline, so
that route also needs a metrics pipeline added before it lands anywhere. Both are why the Makefile
only passes the variables through and does not turn either output on.

## Platform notes

- **Linux / CI**: the Makefile uses `--network host`, so `localhost:8080` and `localhost:9090` work.
- **macOS (Docker Desktop)**: containers run in a VM, and `--network host` would be the VM's
  network, not your Mac's. The Makefile defaults `BASE_URL` and `PROMETHEUS_URL` to
  `host.docker.internal`, which Docker Desktop resolves to the Mac.
- **On the Compose network** (any host): `make perf-smoke PERF_DOCKER_NETWORK=<project>_banking-network BASE_URL=http://api-gateway:8080 PROMETHEUS_URL=http://prometheus:9090`
  (`docker network ls` shows the exact name).
- `--user $(id -u):$(id -g)` keeps result files owned by you. The suite is mounted read-only; only
  `results/` is writable.
- Host port 8081 is shared by user-service and Schema Registry. The suite only uses the gateway,
  so this does not matter here.

## CI

The manual `Reliability` workflow (`suite: slo-smoke` or `slo-load`) starts the whole stack with
the overlay and runs `make perf-slo`; on pull requests it runs `k6 inspect` on every scenario.
`.github/workflows/performance.yml` runs on `workflow_dispatch` and weekly (Sundays 17:50 UTC), not
on pull requests. It pulls and builds the services with retries, starts the data tier healthy, starts the services, waits
on the gateway's health routes and Prometheus, runs `make perf-smoke`, uploads
`tests/performance/k6/results/*.json`, and always runs `docker compose down -v --remove-orphans`.

## Layout

```
tests/performance/k6/
  smoke.ts  load.ts  stress.ts  statement-jobs.ts   scenarios (options, setup, default, teardown)
  slo.ts                                            SLO journeys, one scenario per journey
  compose.perf.yml                                  stack overlay (compliance fixture, no error spike)
  lib/config.ts        env config, money helpers, amounts
  lib/http.ts          tagged requests, 429 counting, setup-only retry
  lib/fixtures.ts      setup(): users, accounts, seed deposits, transfer preflight
  lib/movements.ts     uuid-keyed submit, replay, conflict, outcome polling
  lib/reads.ts         read operations
  lib/mix.ts           the 60/30/10 mix (load and stress)
  lib/reconcile.ts     teardown reconciliation
  lib/prometheus.ts    backlog assertions
  lib/thresholds.ts    shared thresholds
  lib/metrics.ts       custom metrics
  results/             run output (gitignored)
```

There are no checked-in traffic fixtures: all traffic is generated by the scripts, and the scripts
are the automated test that consumes the overlay.

To validate the scripts without a stack: `docker run --rm -v "$PWD/tests/performance/k6:/k6:ro"
grafana/k6:2.4.0 inspect /k6/smoke.ts`. For editor type checking, `npm i -D @types/k6` somewhere
outside this directory is enough; k6 itself strips types and does not type-check.
