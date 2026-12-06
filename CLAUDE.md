# CLAUDE.md

Root context for Claude Code. It holds pointers and repo-wide gotchas only. Each service and top-level area has its own `CLAUDE.md` with local commands and invariants, and those load when you work in that directory. `AGENTS.md` is the tool-agnostic policy (scope, version bumps, PR rules). `README.md` and `architecture.md` describe the runtime topology.

## Codebase map

| Path | What |
|---|---|
| `backend/accounts-service` | Java. Accounts, **ledger gRPC** (:9092), general ledger, statement worker (same image) |
| `backend/transactions-service` | Java. Money movements, transactional outbox → Kafka, query gRPC (:9095) |
| `backend/api-gateway` | Java. Spring Cloud Gateway: JWT, rate limits, per-route resilience |
| `backend/payments-service` | Java. ISO 20022 / Artemis clearing. **Payments overlay only** |
| `backend/{fraud,kyc,cards,disputes,notification,openbanking}-service` | Go, one module per service |
| `backend/{ai,knowledge}-service` | Python (uv). AI worker (Temporal `ai-banking`), document vault + RAG/MCP |
| `backend/user-service` (+ `-tests`) | .NET 10. Issues JWTs |
| `frontend/` | Next.js 16. Server route handlers proxy to the gateway |
| `contracts/` | **Source of truth**: proto, Avro, OpenAPI, JSON events. Generated code is checked in |
| `kubernetes/` | Kustomize `base/` + `overlays/` (local, full, payments-*, provider-isolation, …) |
| `tests/` | Cross-service suites: replay, Temporal integration, chaos, k6, analytics |
| `scripts/` | Codegen, contract drift, replay, version sync, CI helpers |
| `docs/` | Design docs (start with `docs/money-movement-recovery.md`, `docs/add-a-service.md`) |
| `config/` | Compose-side config: OTel Collector, Prometheus/alerts/SLO rules, Grafana, Loki, Artemis, Toxiproxy |
| `database/` | Shared Postgres init, seeds and migrations (see `database/README.md`) |
| `simulation-client/` | Traffic simulator (`src/generated` is generated) |
| `site/` | Static HTML project site |

## Commands

- Whole stack: `docker compose up -d`. Ports: frontend 3000, gateway 8080, user-service 8081, Grafana 3001, Prometheus 9090, Jaeger 16686, Schema Registry 18082 on the host (`redpanda:8081` inside the network).
- **Scope builds and tests to the service you changed.** Each service's `CLAUDE.md` has its single-service and single-test commands and the env vars its DB/Temporal tests need. Without those vars, the tests **skip silently**.
- Java is a Gradle multi-project at the root (JDK 25): `./gradlew :<svc>:test --tests '*ClassName'`. Go: `cd backend/<svc> && go test ./...`. Python: `uv run pytest`.
- Offline replay gate: `make replay-gate SERVICE=<svc>` (pre-commit runs it for changed services; `SKIP_REPLAY=1` skips it).
- Before a PR, use the `verify-change` skill to work out and run the checks for what you touched.

## Repo-wide gotchas

- **Contracts → regenerate.** Any change under `contracts/` needs the generated code regenerated and committed. CI diffs it. See `contracts/CLAUDE.md` for which script writes what. Never hand-edit `gen/`, `generated/`, or `frontend/src/gen/`; settings deny those edits.
- **Version bumps:** bump `serviceVersion` in `backend/<svc>/gradle.properties` when changing a Java service. Never touch `frontend/package.json` / `simulation-client/package.json` versions or the image tags in `kubernetes/base/deployments/*.yaml` (CI syncs them from `VERSION`).
- **Schemas are private.** One Postgres, one schema per service. Never read another service's tables; call its API. notification-service uses MongoDB.
- **Secrets are separate, with no fallbacks:** `MOVEMENT_SECRET` (ledger HMAC, accounts/transactions/cards/payments-worker) ≠ `JWT_SECRET`. gRPC servers for ledger, fraud, kyc and cards use mTLS in Compose (see each service CLAUDE.md), so a new caller of one needs a cert and an `MTLS_ALLOWED_CLIENTS` entry.
- **Request path:** browser → Next.js server routes (relative URLs only, no `NEXT_PUBLIC_API_URL`) → api-gateway → services. Exceptions: the frontend calls KYC and cards over gRPC directly (forwarding `Authorization`), and calls ai-service via `AI_SERVICE_URL`. Notifications go through the gateway like every other HTTP route (no exception).
- **Temporal pattern:** persist DB state plus an outbox row in one transaction, have a worker start the workflow, and let workflows carry IDs and reload state in activities. Workflow changes must stay replay-safe (`workflow.GetVersion`).
- **Java Dockerfiles use the repo root as build context** and COPY only the contracts that service needs. A new contract dependency needs a new COPY line.
- Compose defaults: `ai-service` runs in fixture mode (no live LLM calls); the gateway fault filter is off unless `FAULT_INJECTION_RATE > 0`; transactions-service `ErrorSpikeFilter` is **on** unless `ERROR_SPIKE_ENABLED=false`.
- Observability: OTLP → OTel Collector → Jaeger + Prometheus. Java services must keep OpenTelemetry instrumentation.

## Policy (details in AGENTS.md)

- No demo orchestration, planted defects, or alternate response contracts. Every checked-in traffic fixture must be consumed by an automated test.
- PRs target `main`. Don't stack unless you have to; if you do, label it `stacked`. A change is done only when its commit is on `main`. `.claude/hooks/check-pr-base.sh` enforces the base.

## Keeping this file useful

Keep the root file to pointers and cross-cutting gotchas, and put service-specific facts in that service's `CLAUDE.md`. Put reusable procedures in `.claude/skills/`, and use hooks for anything that must happen every time. Review the Claude config every 3–6 months and after major model releases with the `claude-config-review` skill.
