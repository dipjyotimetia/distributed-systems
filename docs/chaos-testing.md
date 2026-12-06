# Chaos testing

Two complementary setups. Both assert system invariants, not just that "something
failed": money is neither created nor lost, an Idempotency-Key is applied once, the
outbox drains, and the gateway fails in a defined way.

| | Compose + Toxiproxy | Kubernetes + Chaos Mesh |
|---|---|---|
| Run | `make chaos-compose` | `kubectl apply -f kubernetes/chaos/<experiment>.yaml` |
| Faults | latency and outage on Postgres, Redpanda, fraud-service and the gateway's route to transactions-service | pod kill, network delay to Postgres, Kafka partition |
| Assertions | automated, exit status | steady-state script plus SLO alerts ([kubernetes/chaos/README.md](../kubernetes/chaos/README.md)) |
| Where | local, manual CI dispatch | a cluster with Chaos Mesh 2.6+ |

## Compose: `make chaos-compose`

`docker-compose.chaos.yml` adds a Toxiproxy container with four proxies
(`config/toxiproxy.json`) and repoints transactions-service and the gateway at them:

| Proxy | Path |
|---|---|
| `postgres` | transactions-service to Postgres |
| `redpanda` | transactions-service to Redpanda, via a second Kafka listener that advertises `toxiproxy:19093` so clients cannot bypass the proxy after bootstrap |
| `fraud` | transactions-service to fraud-service (gRPC) |
| `transactions-upstream` | api-gateway to transactions-service |

The `fraud` hop is mutual TLS (on by default in Compose). transactions-service dials
`toxiproxy:18080` and verifies the server certificate against that host name, so the dev
CA (`scripts/certs/dev-ca.sh`) puts `DNS:toxiproxy` in fraud-service's certificate. A
`mtls_certs` volume created before that SAN existed is re-issued automatically by
`certs-init` on the next `up`. Toxiproxy forwards TCP, so the TLS session (and its client
certificate) still runs end to end between transactions-service and fraud-service.

accounts-service keeps its direct database connection, so the ledger stays readable and
the test can always read the truth from Postgres. The overlay also sets the response timeout of the gateway's transactions-service route to
3 s (through `SPRING_APPLICATION_JSON`, so other routes keep their normal budgets) and a
latency toxic yields a 504 within seconds.

The chaos stack publishes the same host ports as the default stack (gateway 8080,
Postgres 5432, ...), so stop the default one first (`docker compose down`); `run.sh`
refuses to start if something already answers on port 8080.

`tests/chaos/run.sh` starts the stack under the project name `banking-chaos`, runs
`tests/chaos/chaos_test.py`, and tears everything down (`KEEP_STACK=1` to keep it).
Pass scenario name fragments to run a subset: `tests/chaos/run.sh redpanda fraud`. To run
the test directly against a stack you started yourself, use
`docker compose -f docker-compose.yml -f docker-compose.chaos.yml up -d` and
`python3 tests/chaos/chaos_test.py`.

### Scenarios and what they assert

Each scenario creates traffic with unique Idempotency-Keys, injects the fault, removes
it, retries every unacknowledged key unchanged (as a well-behaved client would), and then
checks the database. The user and accounts are shared across scenarios, so the ledger
checks cover the accumulated history.

1. **Gateway to transactions latency (6 s toxic, 3 s gateway timeout).** Every failure is
   `503` or `504` with `Content-Type: application/problem+json`, `status` equal to the
   HTTP status and `code` of `UPSTREAM_TIMEOUT` or `UPSTREAM_UNAVAILABLE`; at least one
   is a `504`. After recovery all keys apply by plain retry.
2. **Gateway to transactions unreachable.** Same problem+json assertions; the circuit
   breaker may answer `503` quickly, and the test waits out its 10 s open state.
3. **Postgres latency (1.5 s +/- 0.5 s).** Only success or server-side failure statuses;
   gateway-generated failures are problem+json; retries apply every key once.
4. **Postgres outage.** No transfer may be acknowledged (no 2xx) without a database.
5. **Fraud outage.** Follows `FRAUD_FAIL_OPEN`: when true (the default) transfers are
   accepted; when false they are rejected with 400 (the documented contract: fraud
   rejections are HTTP 400 with an empty body, so this scenario depends on it) and leave no completed transaction.
   Run the second variant with `FRAUD_FAIL_OPEN=false make chaos-compose`.
6. **Redpanda outage.** Transfers still succeed; events accumulate unpublished in
   `transactions_service.event_outbox`; after the broker returns the outbox drains within
   120 s with nothing quarantined, and `transactions_outbox_oldest_seconds` recovers.

Invariants checked after every scenario (SQL against Postgres):

- every acknowledged (201) transfer is durable, and no more COMPLETED transfers exist
  than distinct keys were sent
- one transaction row per `(user, Idempotency-Key)`
- no duplicate ledger posting per `(account, operation)`
- every posted operation has two legs that sum to zero
- the customer's total balance equals the opening total
- each account balance equals the `balance_after` of its newest posting

### Reading a failure

The script prints every check as `ok` or `FAIL` and exits non-zero if any failed;
`tests/chaos/results/last-run.txt` keeps the output. A `500` where the test expects
503/504 problem+json from the gateway usually means the failure happened inside
transactions-service and surfaced unmapped; that is a finding about error mapping, not a
test bug.

### Limits

- Scenario 3 and 4 allow `500` because the gateway only converts 502/503/504 and
  timeouts into problem+json; a database failure inside transactions-service reaches the
  client as the service's own 5xx.
- Single-leg `OPENING` and `MANUAL_ADJUSTMENT` postings are excluded from the two-leg
  check; only transfers are driven, no movements ([slos.md](slos.md#known-gaps)).
- The test re-logs-in on 401 and refreshes its token every 9 minutes, so a run may outlast
  a short-lived access token.
- The Redpanda proxy exercises the producer path only. Consumers (notification-service)
  connect directly.
- The overlay has not been run in this repository's CI: the `Reliability` workflow runs
  it on manual dispatch (`suite: chaos`) because it builds and runs the whole stack.

## Kubernetes

See [kubernetes/chaos/README.md](../kubernetes/chaos/README.md) for the experiments, the
steady-state hypothesis of each, and `verify-steady-state.sh`.
