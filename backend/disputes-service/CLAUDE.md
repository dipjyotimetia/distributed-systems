# disputes-service (Go, HTTP + Temporal + gRPC research)

- One binary (`cmd/disputes`): `DISPUTES_MODE=worker` runs the Temporal worker (queue `disputes-escalation`). Otherwise it runs the HTTP API on fixed `:8080` plus the research gRPC server (`DISPUTES_GRPC_PORT` 9096, requires `x-internal-token`).
- Packages: `httpapi` (API, `openapi.gen.go`, `research.go`), `postgres`, `temporal` (`legacy.go` = `escalateDispute`, `investigation.go` = `investigateDisputeV1`), `cases`, `approval`, `audit`, `mtls` (byte-identical copy of the fraud/kyc/cards `internal/mtls/mtls.go`; keep all four identical).
- Research gRPC (:9096) uses mutual TLS when `MTLS_ENABLED=true` with `MTLS_CERT`/`MTLS_KEY`/`MTLS_CA` (optional `MTLS_ALLOWED_CLIENTS`, e.g. the ai-service worker identity); `x-internal-token` (`DISPUTES_INTERNAL_TOKEN`, constant-time compare) is required either way. The client to transactions-service query gRPC (:9095) stays **plaintext**: transactions-service does not serve mTLS there.
- Outbox dispatch (`Dispatch`, `dispatchSignals`) logs a failing row, keeps it queued and continues with the rest of the batch. There is no per-row attempt count (the schema lives in `kubernetes/overlays/full/schema.sql`).

## Test (CI needs >80% coverage)
```
docker run -d -p 127.0.0.1:7233:7233 temporalio/temporal:1.11.0 server start-dev --ip 0.0.0.0 --headless
DISPUTES_TEST_TEMPORAL_ADDRESS=127.0.0.1:7233 \
DISPUTES_TEST_DATABASE_URL=postgres://postgres:password@127.0.0.1:5432/postgres?sslmode=disable \
go test -race -p 1 ./...
```
- `-p 1` is required: packages share one DB and outbox. Without the env vars the DB/Temporal tests skip silently and coverage drops. Coverage flags are in `.github/workflows/ci.yml`.

## Generated code (don't hand-edit)
- `gen/` (`contracts/proto/transactions/query.proto`, `disputes/research.proto`) and `internal/httpapi/openapi.gen.go` (`contracts/openapi/disputes.yaml`). The commands are in `scripts/check-contract-drift.sh`.
- `internal/generated/` comes from `bash scripts/workflow-proto.sh`.

## Invariants
- The schema is SQL in `kubernetes/overlays/full/schema.sql` (tests load it directly). After changing it, bump the `banking-workflow-bootstrap-vN` Job name (`docs/audit-and-approvals.md`). `reason_code` is optional on file (`UNAUTHORIZED`, `DUPLICATE`, `NOT_RECEIVED`, `NOT_AS_DESCRIBED`, `CANCELLED`, `OTHER`); a blank code is stored as empty.
- **Persist, then start.** A case and a `workflow_outbox` row are written in one transaction. The worker starts workflows (ID `dispute-<caseID>`), and `signal_outbox` waits for the workflow outbox. Workflow input is `CaseRevision{CaseId, Revision}`; state is reloaded in activities.
- A customer withdraws only an `OPEN` dispute with no pending resolution (`POST /api/v1/disputes/{id}/withdraw`). The case becomes `WITHDRAWN`, which ends the investigation the same way `RESOLVED` does. Escalated and resolved cases conflict. A repeat withdrawal returns the withdrawn case. Operators cannot resolve a `WITHDRAWN` case or propose, approve or reject a resolution on it (conflict).
- `TestReplayLegacyHistory` replays `internal/temporal/testdata/legacy-escalation.json`. Keep workflows deterministic, and use `workflow.GetVersion` for changes. `investigateDisputeV1` continues as new (carrying the latest `CaseRevision`, pending signals folded in) after 200 iterations or when the server suggests it, behind `GetVersion("investigation-continue-as-new")`.
- Four-eyes thresholds use the authoritative amount from transactions-service (gRPC `:9095`, caller's JWT forwarded), never the declared amount. Unknown amount or currency fails closed.
- AI research (`disputeResearchV1` on `ai-banking`) is best-effort.
