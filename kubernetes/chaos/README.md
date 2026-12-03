# Chaos experiments (Chaos Mesh)

Fault-injection experiments for the Kubernetes deployment. They need
[Chaos Mesh](https://chaos-mesh.org/) installed in the cluster (2.6 or newer) and the
banking stack running in `banking-app`. They are test assets, not part of the base
deployment: nothing here is referenced from `kubernetes/base`. `kustomization.yaml` lists
only the least destructive experiment (Postgres delay); apply pod kill and the Kafka
partition deliberately with `kubectl apply -f`.

The Compose equivalent, using Toxiproxy, is `make chaos-compose`
(see [docs/chaos-testing.md](../../docs/chaos-testing.md)).

## Running an experiment

1. Start a steady stream of traffic so there is something to disturb, and keep it
   running for the whole experiment:
   `BASE_URL=http://localhost:8080 PROMETHEUS_URL=http://localhost:9090 make perf-slo PROFILE=load HOLD=10m`
   (after `kubectl -n banking-app port-forward svc/banking-gateway 8080:80`).
   Its `setup()` posts one transfer each way first and stops if they stay `PENDING`, so the
   cluster needs a reachable compliance provider for transfers, for example the
   `provider-isolation` overlay (`kubernetes/overlays/provider-isolation`).
2. Apply one experiment: `kubectl apply -f kubernetes/chaos/<file>.yaml`.
3. Watch the SLO dashboard (Grafana, "Banking SLOs") and the alerts in Prometheus.
4. After the experiment's `duration` plus a recovery period, delete it and check the
   steady state: `kubectl delete -f kubernetes/chaos/<file>.yaml && kubernetes/chaos/verify-steady-state.sh`.

`verify-steady-state.sh` reads Postgres through `kubectl exec` and Prometheus through
`PROMETHEUS_URL` (default `http://localhost:9090`, via
`kubectl -n observability port-forward svc/prometheus 9090`).

## Experiments and hypotheses

Steady state, before and after every experiment:

- The ledger invariants hold: no duplicate posting per `(account, operation)`, every
  two-account operation sums to zero, no Idempotency-Key applied twice, every balance
  equals its last posting.
- The outbox has no unpublished row older than two minutes and no quarantined row.
- No `severity="page"` SLO alert is firing (`docs/slos.md`).

| File | Fault | Hypothesis during the fault | Hypothesis after recovery |
|---|---|---|---|
| `transactions-pod-kill.yaml` | Kill one `banking-transactions` pod (`pod-kill`) while transfers run | With `replicas: 1` (the base default) requests in the restart window fail fast as 503/504 `application/problem+json` from the gateway, never as a hung connection or a bare 5xx page; writes interrupted mid-flight are either fully applied or not at all. With 2 or more replicas and the Service routing around the dead pod, the transfer error ratio stays under the 1% SLO budget. | Retrying every unacknowledged `Idempotency-Key` applies each transfer exactly once; ledger invariants hold; outbox drains. |
| `transactions-pod-kill-schedule.yaml` | The same kill every 2 minutes (soak) | As above, repeatedly. Burn-rate alerts may reach `ticket` severity but must not page while at least two replicas run. | As above. |
| `postgres-network-delay.yaml` | 300 ms +/- 100 ms on every packet from transactions-service to Postgres for 5 minutes | Transfer p95 rises, the gateway turns requests that exceed its response timeout into 504 problem+json, circuit breaker may open and answer 503 with `Retry-After`. No transfer is acknowledged without being durable. | Latency returns to the SLO within one rate window (5 minutes); ledger invariants hold. |
| `kafka-partition.yaml` | transactions-service cannot reach Kafka (both directions) for 3 minutes | Transfers keep succeeding because the event is written to `event_outbox` in the same database transaction. `transactions_outbox_oldest_seconds` grows towards 180 s, so `FinancialOutboxStalled` (120 s) fires as designed. | The relay publishes the backlog within 2 minutes of the partition healing; `transactions_outbox_oldest_seconds` returns below 30 s; no row is quarantined; downstream consumers see each event once per outbox row. |

## How each hypothesis is checked

- Gateway behaviour: the load run's `http_req_failed{op:transfer}` threshold and the
  `GatewayAvailability` panel; a 5xx that is not 503/504 problem+json is a finding.
- Idempotent retry: `tests/performance/k6/slo.ts` replays every fifth accepted key and fails
  unless the same transaction id comes back, and its teardown reconciliation at the end
  of the run fails if any posting was duplicated or lost across the disruption.
- Ledger and outbox invariants: `verify-steady-state.sh`.
- Alerts: `ALERTS{alertstate="firing"}` in Prometheus. The expected alerts per
  experiment are listed above; any other page-severity alert is a finding.

## Notes

- Selectors use the `app` label (`banking-transactions`, `banking-postgres`,
  `banking-kafka`), which the base Deployments set.
- `partition` and `delay` are enforced with tc/iptables in the target's network
  namespace, so Chaos Mesh needs privileged access on the node. On Kind this works out
  of the box; on managed clusters check your policy for the Chaos Mesh daemon.
- Istio sidecars are injected in the base overlay. Network chaos still applies, but
  mesh retries can mask the fault from the application; look at the sidecar's metrics
  if results look too good.
