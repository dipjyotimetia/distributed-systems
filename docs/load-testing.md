# Load testing

k6 scripts in `tests/load/` exercise the four customer journeys through the gateway and
fail the run when an SLO threshold is breached ([slos.md](slos.md)). They are
application test assets: they create their own synthetic users, assert behaviour, and
exit non-zero on regression.

## Run it

```bash
docker compose up -d                  # frontend :3000, gateway :8080
make load-smoke                       # 30 s, a trickle of traffic: wiring and correctness
make load-test                        # ramp 1 min, hold 5 min, ramp down: SLO evidence
BASE_URL=http://localhost:3000 make load-smoke   # through the Next.js server routes instead
```

`tests/load/run.sh` uses a local `k6` when installed and otherwise the `grafana/k6`
container (`--network host`, so `localhost` is the host). For a Kubernetes cluster
port-forward the gateway (`kubectl -n banking-app port-forward svc/banking-gateway 8080:80`)
and use the same commands. A JSON summary is written to `tests/load/results/` (ignored by
git). To run it in CI use the manual `Reliability` workflow (`suite: load-smoke` or
`load-test`); it starts the Compose stack first.

## Journeys

| Scenario | What it does | Pass criteria |
|---|---|---|
| `login` | `POST /api/v1/users/login` for a pool user | 200 and a token |
| `account_read` | `GET /api/v1/accounts/{id}` for the user's own accounts | 200 and the requested id |
| `transfer` | `POST /api/v1/transactions/transfer` between the user's two accounts with a fresh `Idempotency-Key`; every fifth accepted key is replayed | 201; replay returns the same transaction id. 400 (business rejection such as insufficient funds) is counted, not failed |
| `movement` | `POST /api/v1/movements` (TRANSFER intent, `LOAD_MOVEMENT_CURRENCY`, default USD) with a fresh `Idempotency-Key`; every fifth key replayed | 202 and an id; replay returns the same id |
| `statement_export` | `POST /api/v1/accounts/{id}/export-statement` | 200 and `status: exported` |

`setup()` registers `LOAD_USERS` synthetic customers (`load<run>u<n>@load.example.test`)
and gives each a checking and a savings account holding `LOAD_INITIAL_BALANCE`.
Transfers stay inside a customer's own pair, so the pool total never changes.
`teardown()` reads every balance and fails the run (`ledger_conserved`) if the total is
not exactly what setup deposited: a duplicated or lost posting shows up here even when
every HTTP status looked fine.

## Rate limiting and token lifetime

The gateway rate-limits per client IP, with a tighter bucket on the authentication
endpoints (register and login). A load generator is a single client IP, so the script
paces itself:

- `setup()` sleeps `LOAD_SETUP_PAUSE` seconds (default 0.6) between calls.
- The login scenario defaults to at most `LOAD_LOGIN_RPS` = 2 requests per second.
- A 429 is retried after its `Retry-After` header (up to `LOAD_RATE_LIMIT_RETRIES`, default
  10). A 429 that survives the retries is counted in the separate `rate_limited` metric
  and is excluded from error rates and latency; it is never an SLO error.
- Access tokens are short lived (15 minutes). Each VU caches its token for
  `LOAD_TOKEN_TTL_MS` (10 minutes), re-logs-in on any 401 and retries once, and
  `teardown()` does the same, so long runs keep working.

To measure beyond the default limits, raise the gateway's rate-limit settings for the run
(the `GATEWAY_RATE_LIMIT_*` environment variables documented in the api-gateway
`application.yml`) and set `LOAD_LOGIN_RPS` accordingly. A high `rate_limited` count means
the run measured the limiter, not the services.

## Thresholds

Defined in `tests/load/banking.js` from `tests/load/lib/config.js`; override with
environment variables.

| Threshold | Default | Variable |
|---|---|---|
| login p95 | 1500 ms | `SLO_LOGIN_P95_MS` |
| account read p95 | 500 ms | `SLO_READ_P95_MS` |
| transfer p95 | 1500 ms | `SLO_TRANSFER_P95_MS` |
| statement export p95 | 5000 ms | `SLO_STATEMENT_P95_MS` |
| movement p95 | same as transfer | `SLO_TRANSFER_P95_MS` |
| error rate per journey | under 1% | `SLO_ERROR_RATE` |
| idempotent replay matches | 100% | none |
| ledger conserved | 100% | none |

Other settings: `BASE_URL`, `PROFILE` (`smoke` or `load`), `LOAD_USERS` (3 for smoke, 20
for load), `LOAD_USER_PASSWORD`, `LOAD_RAMP` and `LOAD_HOLD` (durations for the load
profile; the Chaos Mesh README uses `LOAD_HOLD=10m`).

## Notes and limits

- Arrival-rate executors keep the request rate fixed, so a slow system queues work rather
  than hiding the slowdown by lowering throughput (no coordinated omission). If k6
  reports dropped iterations the stack could not keep up with the configured rate.
- Each customer's transfers are sequential per virtual user but different VUs share a
  customer (`vu id mod users`), so concurrent transfers on the same accounts do happen.
- Registration and login use real credential hashing, which is CPU heavy on a laptop.
  If `login` breaches its p95 on a small machine, lower the rate before relaxing the SLO.
- Combine with `make chaos-compose` ([chaos-testing.md](chaos-testing.md)) or the Chaos
  Mesh experiments to see the SLO dashboard under failure.
