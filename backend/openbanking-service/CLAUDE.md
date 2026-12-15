# openbanking-service (Go, HTTP :8097) — CDR-style consent API

Read `docs/open-banking.md` before changing behaviour.

- Layout: `cmd/openbanking` (+ 1-minute expiry sweep), `internal/httpapi` (customer + `/cds-au/**` handlers, `openapi.gen.go`), `internal/auth`, `internal/bank` (HTTP client to accounts and transactions, bypassing the gateway), `internal/store` (`Migrate` under an advisory lock), `internal/domain`.
- Test: `OPENBANKING_TEST_DATABASE_URL=postgres://... go test -race -p 1 ./...` (`-p 1`: the store and httpapi packages share one DB and deadlock in parallel). Store and e2e tests skip without it. `TestRoutesAreInTheContract` checks served paths against `contracts/openapi/openbanking.yaml`.
- `openapi.gen.go` is generated (command in `scripts/check-contract-drift.sh`). Params are plain strings on purpose, so CDR errors are handled in the handlers.
- DB: schema `openbanking`, role `openbanking_service_user`.
- `/api/v1/health` (API port and `METRICS_PORT`) pings the DB with a 2s timeout and answers 503 when it is unreachable. k8s uses it for readiness; liveness is a TCP probe so a DB outage doesn't restart the pod.

## Invariants
- `JWT_SECRET`, `OPENBANKING_TOKEN_SECRET`, and `OPENBANKING_INTERNAL_SECRET` are all required and must all differ (the last two ≥32 bytes).
- Upstream calls use a 1-minute internal token (`aud=openbanking-internal`). accounts accepts the account list and `GET /api/v2/accounts/{id}/balances`. transactions accepts the list and `GET /api/v1/transactions/{id}`. Adding an upstream path means changing those allowlists too.
- No consent caching: a revocation applies on the next call. A failed audit write → 500 (fail closed). Expiry is checked on every request.
- Banking transactions are published with CDR status `POSTED` (completed) or `PENDING` (pending or held). Failed and cancelled rows are omitted. The upstream list is not filtered by status, so a page can be shorter than requested when it contained unposted rows. Transaction detail serves the same set and is 404 for a failed or cancelled one.
