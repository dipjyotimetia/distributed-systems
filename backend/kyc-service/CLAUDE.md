# kyc-service (Go, gRPC + Temporal)

- One binary (`cmd/kyc`): API by default, Temporal worker + outbox dispatcher with `KYC_MODE=worker` (Compose `kyc-worker`). Queue `kyc-review`, workflow type `Review` (registered by function name; older docs said `reviewKycV1` — do not rename, it would orphan running histories), signal `kycDecisionV1`.
- API mode exits at startup unless `JWT_SECRET` is ≥32 bytes. `/api/v1/health` (`METRICS_PORT`) pings the DB and returns 503 on failure.
- Packages: `rpc` (gRPC 8091), `store` (Postgres, `Migrate`, outbox), `workflow`, `screen` (`Assess` approves a structured document id, declines an explicit `REJECT` reference, and sends anything else to an operator; `Outcome` remains only so histories that screened inline stay replayable), `approval` (four-eyes), `audit` (HMAC chain, identical copy in disputes), `auditapi` (operator audit HTTP on `KYC_AUDIT_PORT` 9093, not routed by the gateway).
- Test: `KYC_TEST_DATABASE_URL=postgres://postgres:password@127.0.0.1:5432/postgres?sslmode=disable go test ./...`. DB tests skip silently without it. `internal/workflow/replay_test.go` replays recorded histories (`testdata/`); if a workflow change fails it, use `workflow.GetVersion` rather than recording them again.
- Generated: `gen/` (`contracts/proto/kyc`) and `internal/auditapi/contract/openapi.gen.go` (`contracts/openapi/kyc-audit.yaml`). `scripts/check-contract-drift.sh` holds the exact commands.
- DB: schema `kyc`, role `kyc_service_user` (`kubernetes/base/database/kyc-bootstrap.sql`). Tables are created at startup by `store.Migrate` under an advisory lock.

## Invariants
- **Persist, then start.** `Apply` writes the case and an outbox row in one transaction. `submitted_at` is that row's `created_at` as RFC3339 UTC. The worker claims rows (`SKIP LOCKED`), starts the workflow with ID = case UUID (`REJECT_DUPLICATE`, AlreadyStarted = success), then calls `MarkStarted`.
- The workflow carries only `CaseID` and reloads state via activities. Decisions are committed before signalling. The periodic recheck is behind `workflow.GetVersion("kyc-decision-recheck")`; screening runs in the `Screen` activity behind `GetVersion("kyc-screen-activity")` (old histories screen inline). Use `GetVersion` for any workflow logic change.
- `audit_events` is append-only (triggers). `AUDIT_HMAC_KEY` is required.
