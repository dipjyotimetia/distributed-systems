# Offline WireMock replay fixtures

Committed request suites and WireMock stub mappings used by the CI `replay-gate` matrix.

| Service | Path | Command |
|---------|------|---------|
| api-gateway | `services/api-gateway/` | `make replay-gate` |
| user-service | `services/user-service/` | `make replay-validation` or `make replay-gate SERVICE=user-service` |
| accounts-service | `services/accounts-service/` | `make replay-gate SERVICE=accounts-service` |
| transactions-service | `services/transactions-service/` | `make replay-gate SERVICE=transactions-service` |
| notification-service | `services/notification-service/` | `make replay-gate SERVICE=notification-service` |
| ai-service | `services/ai-service/` | `make replay-gate SERVICE=ai-service` |

Per-service harness config lives in [`scripts/replay/services/<service>.env`](../../scripts/replay/services/). Shared tools and the entrypoint are under [`scripts/replay/`](../../scripts/replay/).

Run outputs go to `backend/<service>/replay-results/` (git-ignored).

Each run applies four gates: status codes (`drive_suite.py`), schema and contract coverage (`schema_validate.py`), business invariants (`property_validate.py`, when `invariants.json` exists) and stub usage (`stub_usage.py`). The stub-usage gate fails when the service sends WireMock a request no stub matches, or when a stub is never hit (an orphan fixture). It waits up to 15 seconds for asynchronous calls. Set `STUB_USAGE_VALIDATE=0` in a service config only while fixing such a suite.
