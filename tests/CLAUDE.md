# tests/ (cross-service suites; unit tests live in each service)

| Dir | What | Run |
|---|---|---|
| `replay/services/<svc>/` | Offline WireMock replay (requests, invariants, stubs). Config: `scripts/replay/services/<svc>.env` | `make replay-gate SERVICE=<svc>` (user-service: `make replay-validation`) |
| `integration/temporal/` | Go journey harness, one fresh Compose project per scenario (Compose ≥2.24.4) | `make test-integration-temporal` (`MICROSVC_SCENARIO=...`). See `integration/README.md` |
| `integration/` payments | Payments overlay journeys | `make test-integration-payments[-kind]` |
| `analytics/` | Offline unittests: ClickHouse DDL vs Avro, GitOps manifests | `python3 -m unittest discover -s tests/analytics -v` |
| `chaos/` | Toxiproxy scenarios on Compose | `make chaos-compose` (`FRAUD_FAIL_OPEN=false`, `KEEP_STACK=1`) |
| `performance/k6/` | k6 via pinned image | `make perf-stack-up && make perf-smoke` (CI gate), then `perf-stack-down` |
| `pqc/` | Self-test for `scripts/check-pqc.sh` | `make check-pqc` |

- Every checked-in traffic fixture must be consumed by an automated test. Generated recordings and `backend/<svc>/replay-results/` stay gitignored.
- Don't add demo orchestration or planted defects here (see `AGENTS.md`).
- `tests/integration/temporal/openapi` is generated (`make generate-openapi-temporal`).
