# CLAUDE.md

Root context for Claude Code. It holds pointers and repo-wide gotchas only. Each service and top-level area has its own `CLAUDE.md` with local commands and invariants, and those load when you work in that directory. `AGENTS.md` is the tool-agnostic policy (scope, version bumps, PR rules). `README.md` and `architecture.md` describe the runtime topology.

## Not where you'd guess

The layout is visible from the tree; these are the parts that aren't.

- The ledger is a gRPC server (:9092) inside `backend/accounts-service`, which also runs the general ledger and the statement worker from the same image.
- `backend/payments-service` (ISO 20022 / Artemis clearing) runs only on the payments Compose files and Kubernetes overlays, not in the default stack.
- `backend/user-service` (.NET) is the only service that issues JWTs; every other backend validates them itself.
- `contracts/` is the source of truth for proto, Avro, OpenAPI and JSON events, and the generated code is checked in next to each consumer.
- `config/` is Compose-side config only (OTel Collector, Prometheus rules, Grafana, Loki, Artemis, Toxiproxy); Kubernetes config lives under `kubernetes/`.
- `docs/money-movement-recovery.md` and `docs/add-a-service.md` are the design docs to start from.

## Commands

- Whole stack: `docker compose up -d`. Ports: frontend 3000, gateway 8080, user-service 8081, Grafana 3001, Prometheus 9090, Jaeger 16686, Schema Registry 18082 on the host (`redpanda:8081` inside the network).
- Scope builds and tests to the service you changed, because the whole monorepo suite takes far longer than one service's. Each service's `CLAUDE.md` has its single-service and single-test commands and the env vars its DB/Temporal tests need. Without those vars, the tests skip silently.
- Java is a Gradle multi-project at the root (JDK 25): `./gradlew :<svc>:test --tests '*ClassName'`. Go: `cd backend/<svc> && go test ./...`. Python: `uv run pytest`.
- Offline replay gate: `make replay-gate SERVICE=<svc>` (pre-commit runs it for changed services; `SKIP_REPLAY=1` skips it).
- Done means `scripts/check.sh` passes: it runs the policy checks and unit tests for what the diff touches (a Stop hook runs it in cloud sessions). The `verify-change` skill covers the slower checks CI also runs, and the `verify` skill drives the real app for a user-facing change.

## Repo-wide gotchas

- **Contracts → regenerate.** Any change under `contracts/` needs the generated code regenerated and committed. CI diffs it. See `contracts/CLAUDE.md` for which script writes what. Never hand-edit `gen/`, `generated/`, or `frontend/src/gen/`; settings deny those edits.
- **Version bumps:** bump `serviceVersion` in `backend/<svc>/gradle.properties` when changing a Java service. Never touch `frontend/package.json` / `simulation-client/package.json` versions or the image tags in `kubernetes/base/deployments/*.yaml` (CI syncs them from `VERSION`).
- **Schemas are private.** One Postgres, one schema per service. Call another service's API rather than reading its tables, so each service can change its schema without breaking others. notification-service uses MongoDB.
- **Secrets are separate, with no fallbacks:** `MOVEMENT_SECRET` (ledger HMAC, accounts/transactions/cards/payments-worker) ≠ `JWT_SECRET`. gRPC servers for ledger, fraud, kyc and cards use mTLS in Compose (see each service CLAUDE.md), so a new caller of one needs a cert and an `MTLS_ALLOWED_CLIENTS` entry.
- **Request path:** browser → Next.js server routes (relative URLs only, no `NEXT_PUBLIC_API_URL`) → api-gateway → services. Exceptions: the frontend calls KYC and cards over gRPC directly (forwarding `Authorization`), and calls ai-service via `AI_SERVICE_URL`. Notifications go through the gateway like every other HTTP route (no exception).
- **Temporal pattern:** persist DB state plus an outbox row in one transaction, have a worker start the workflow, and let workflows carry IDs and reload state in activities. Workflow changes must stay replay-safe (`workflow.GetVersion`).
- **Java Dockerfiles use the repo root as build context** and COPY only the contracts that service needs. A new contract dependency needs a new COPY line.
- Compose defaults: `ai-service` runs in fixture mode (no live LLM calls); the gateway fault filter is off unless `FAULT_INJECTION_RATE > 0`; transactions-service `ErrorSpikeFilter` is off unless `ERROR_SPIKE_ENABLED=true`.
- Observability: OTLP → OTel Collector → Jaeger + Prometheus. Java services keep their OpenTelemetry instrumentation, because the Jaeger traces and SLO dashboards depend on it.

## Policy (details in AGENTS.md)

- No demo orchestration, planted defects, or alternate response contracts. Every checked-in traffic fixture must be consumed by an automated test.
- Settings deny commands that can't be undone (discarding uncommitted work, force pushes, merging PRs, deleting volumes, publishing) and edits to the hooks, settings and `scripts/check.sh`. If one blocks you, say so rather than working around it.
- PRs target `main`. Don't stack unless you have to; if you do, label it `stacked`. A change is done only when its commit is on `main`. `.claude/hooks/check-pr-base.sh` enforces the base.
