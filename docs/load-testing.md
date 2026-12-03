# Load testing

There is one k6 suite: [`tests/performance/k6/`](../tests/performance/k6/README.md). It is
TypeScript, runs from the pinned `grafana/k6` image through `make`, and creates its own
synthetic users, asserts behaviour and money correctness, and exits non-zero on regression.

| Target | Scenario | Use it for |
|---|---|---|
| `make perf-slo` | `slo.ts`, `PROFILE=smoke` | 30 s of every SLO journey: wiring and correctness |
| `make perf-slo PROFILE=load` | `slo.ts`, ramp, hold, ramp down | SLO evidence ([slos.md](slos.md)) and steady traffic for chaos experiments |
| `make perf-smoke` | `smoke.ts` | Exact per-movement balance checks and contract probes (the weekly CI gate) |
| `make perf-load` / `make perf-stress` | `load.ts` / `stress.ts` | Throughput of the movement path and where it bends |
| `make perf-statements` | `statement-jobs.ts` | Temporal statement-job throughput |

Start the stack with the performance overlay first (`make perf-stack-up`, or
`docker compose -f docker-compose.yml -f tests/performance/k6/compose.perf.yml up -d`): it
points transfer screening at the local compliance fixture and turns off the error spike, and
without it transfers cannot post.

## SLO journeys (`slo.ts`)

One arrival-rate scenario per journey in [slos.md](slos.md), so each journey's rate is fixed
whatever the others do:

| Scenario | Request | Pass criteria |
|---|---|---|
| `login` | `POST /api/v1/users/login` | 200 and a token |
| `account_read` | `GET /api/v1/accounts/{id}` | 200 and the requested id |
| `transfer` | `POST /api/v1/transactions/transfer` between the customer's own accounts, fresh `Idempotency-Key`, every fifth accepted key replayed | 201; the replay returns the same id. A 400 business rejection is counted, not failed |
| `movement` | `POST /api/v1/movements` (`TRANSFER`), every fifth key replayed | 202 and an id; the replay returns the same id |
| `statement_export` | `POST /api/v1/accounts/{id}/export-statement` | 200 and `status` `exported` (or `generated` when the stack has no S3 bucket) |

Thresholds mirror the objectives with a margin, because a Compose stack shares one machine
with the generator:

| Threshold | Default | Variable |
|---|---|---|
| login p95 | 1500 ms | `SLO_LOGIN_P95_MS` |
| account read p95 | 500 ms | `SLO_READ_P95_MS` |
| transfer and movement submit p95 | 1500 ms | `SLO_TRANSFER_P95_MS` |
| statement export p95 | 5000 ms | `SLO_STATEMENT_P95_MS` |
| failed requests, overall and per journey | under 1% | `SLO_ERROR_RATE` |
| idempotent replays return the original id | 100% | none |
| teardown: ledger reconciles, pair totals conserve the seed, no holds, backlog drained | 0 violations | none |

Other settings: `USERS` (3 for smoke, 40 for load), `LOGIN_RATE` (1/s, under the gateway's
per-IP auth bucket), `RAMP_UP`, `HOLD`, `RAMP_DOWN` (load profile). Each VU re-logs in a user
after `TOKEN_TTL_MS` (10 minutes) or on a 401, and teardown logs every user in again, so long
holds work. Any 429 fails the run (`rate_limited_responses`): raise `USERS` or lower the rates.

In CI, the manual `Reliability` workflow (`suite: slo-smoke` or `slo-load`) starts the stack
with the overlay and runs `make perf-slo`. Combine a load run with `make chaos-compose`
([chaos-testing.md](chaos-testing.md)) or the Chaos Mesh experiments to see the SLO dashboard
under failure.
