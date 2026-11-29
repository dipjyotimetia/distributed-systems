# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

`AGENTS.md` is the canonical, tool-agnostic agent guide (repository scope, version-bump policy, implementation rules). Read it first; this file only adds what's needed to be productive quickly. `README.md`, `architecture.md`, and `plan.md` are the other primary references.

## Commands

Local stack: `docker compose up -d` (frontend :3000, gateway :8080, Grafana :3001, Prometheus :9090, Jaeger :16686). Host port 8081 is shared by user-service and Schema Registry, so check those from inside the network (`docker compose exec ...`).

| Area | Build / run | Test | Single test |
|---|---|---|---|
| Java (Gradle multi-project from repo root: `accounts-service`, `api-gateway`, `transactions-service`, `payments-service`; JDK 25 toolchain) | `./gradlew :accounts-service:bootJar` / `:bootRun` | `./gradlew test` or `./gradlew :accounts-service:test` | `./gradlew :accounts-service:test --tests 'com.example.SomeTest.method'` |
| Go (each service is its own module: fraud, kyc, cards, disputes, notification) | `cd backend/<svc> && go build ./...` | `go test ./...` | `go test ./internal/cases -run TestName` |
| Python (`ai-service`, `knowledge-service`, uv) | `uv sync` | `uv run pytest` | `uv run pytest tests/test_x.py::test_name` |
| .NET (`user-service`) | `dotnet build` | — | — |
| Frontend (Next.js 16) | `cd frontend && npm ci && npm run dev` | `npm test` (Jest), `npm run test:e2e` (Playwright) | `npx jest path/to/file.test.ts -t 'name'` |

Other things you'll need:
- Lint/format frontend: `npm run lint`, `npm run format:check`.
- Flyway: `./gradlew :accounts-service:flywayMigrate` (needs `FLYWAY_PASSWORD`).
- Go tests that need infra read env vars, e.g. disputes needs `DISPUTES_TEST_TEMPORAL_ADDRESS` + `DISPUTES_TEST_DATABASE_URL`, kyc needs `KYC_TEST_DATABASE_URL` (see `.github/workflows/ci.yml` for the exact setup). CI requires >80% coverage for disputes-service.
- Offline WireMock replay gate (no vendor keys needed): `make replay-gate SERVICE=<svc>`. Suites are in `tests/replay/services/<svc>/` and configs in `scripts/replay/services/<svc>.env`. The pre-commit hook (`make install-git-hooks`) runs it for services you changed. Skip it with `SKIP_REPLAY=1`.
- Temporal journey integration tests: `make test-integration-temporal` (see `tests/integration/README.md`).
- CI also runs `scripts/verify-frontend-isolation.sh`.

## Contracts and generated code

Contracts in `contracts/` are the source of truth. Generated code is checked in, and CI diffs it, so regenerate after any contract change:
- `contracts/proto/`: gRPC (ledger, transactions query, disputes research, kyc, cards). Frontend TS stubs go in `frontend/src/gen` via `bash scripts/frontend-proto.sh` (Buf + protoc-gen-es, pinned versions). Go/Python stubs go into each service's `gen/` dir. Check them with `scripts/check-contract-drift.sh`.
- `contracts/avro/`: Kafka event schemas (Confluent wire format via Redpanda Schema Registry). Codegen is `scripts/avro-gen.sh`. Kafka payloads are Avro, not protobuf. `KAFKA_VALUE_FORMAT=json` switches to JSON.
- `contracts/openapi/`: HTTP APIs. Go OpenAPI servers and Temporal clients come from `scripts/generate-openapi-*.sh` / `make generate-openapi-temporal`.

## Architecture (big picture)

- **Request path:** browser → Next.js server routes (relative URLs only, no `NEXT_PUBLIC_API_URL`) → `api-gateway` (JWT, resilience) → services. Exception: Next.js route handlers call the KYC and cards Go servers directly over gRPC, passing the incoming `Authorization` header as metadata. The AI chat proxy calls `ai-service` directly through `AI_SERVICE_URL`.
- **Money movement:** `transactions-service` calls the accounts ledger over gRPC (`accounts-service:9092`) and calls fraud over gRPC. Fraud fails open unless `FRAUD_FAIL_OPEN=false`. It writes `transaction-events` / `movement-lifecycle-v1` through a transactional outbox (`transactions_service.event_outbox`) in the same DB transaction as the ledger row. The relay leases one row at a time (`claimed_until` + `claim_token`, `TRANSACTIONS_OUTBOX_LEASE_SECONDS`), sends outside the claim transaction, marks it published only if its token still matches, quarantines poison rows (`failed_at`), and prunes after a retention window. Idempotency-Key is recorded on completed movements. Details: `docs/money-movement-recovery.md`.
- **Internal gRPC:** cards → fraud + ledger; disputes → transactions query (`:9095`, using the caller's JWT); ai-worker ↔ disputes research.
- **Temporal:** one shared dev server in Compose. The pattern is to store DB state and the workflow start together, then have workflows carry IDs and reload state through activities. Queues: `disputes-escalation` (disputes-worker), `accounts-statement-exports` (statement-worker, accounts image), `kyc-review` (kyc-worker), `ai-banking` (ai-worker: LiteLLM, guardrails, read-only banking tools, `disputeResearchV1`), and payments queues on the payments overlay only.
- **Data:** a single Postgres with one schema per service in Compose. Treat each schema as private and never read another service's tables. MongoDB backs notification-service. knowledge-service owns document blobs (RustFS/S3) and embeddings.
- **Secrets and DB roles:** `MOVEMENT_SECRET` (ledger movement HMAC) is required by accounts, transactions and cards and is separate from `JWT_SECRET`; there is no fallback. kyc and cards connect as `kyc_service_user` / `cards_service_user`, created by the `kyc-schema` / `cards-schema` Compose services. Gateway business routes have per-route circuit breakers and timeouts under `gateway.resilience.*`.
- **Defaults to be aware of:** Compose runs `ai-service` in fixture mode, so it makes no live LLM calls. The gateway fault filter is off unless `FAULT_INJECTION_RATE > 0`. `payments-service` exists only on the Artemis/payments overlays.
- **Observability:** OTLP → OTel Collector (`config/otel-collector.yaml` for Compose, `kubernetes/observability/` for K8s) → Jaeger, plus Prometheus. Java services must keep OpenTelemetry instrumentation.
- **Deploy:** Kustomize base in `kubernetes/base`, with overlays (`local`, full, payments, provider-isolation) under `kubernetes/overlays/`. A new service follows `docs/add-a-service.md`.

## Rules worth repeating from AGENTS.md

- Bump `serviceVersion` in `backend/<service>/gradle.properties` in any PR that changes that Java service's code.
- Never touch `frontend/package.json` / `simulation-client/package.json` versions or the image tags in `kubernetes/base/deployments/*.yaml`. CI syncs those from `VERSION`.
- Don't add demo orchestration, planted defects, or alternate response contracts to this repo. Every checked-in traffic fixture must be consumed by an automated test.
- `openwiki/` pages are generated, so don't hand-edit them.
- PRs target `main`. Don't stack unless you have to; if you do, label it `stacked` and retarget to `main` before merging. A change is done only when its commit is on `main` (`git merge-base --is-ancestor`). A hook in `.claude/hooks/check-pr-base.sh` enforces the base for `gh pr create` / `gh pr merge`.
