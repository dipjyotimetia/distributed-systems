# Operational runbook

Maintainer and contributor procedures for this repository. Commands and paths below are taken from the repo (Makefile, Compose files, workflows, and existing docs). Prefer those sources when something here and a service `CLAUDE.md` disagree.

Related ops docs (do not duplicate them):

| Doc | Use when |
|---|---|
| [TROUBLESHOOTING.md](../TROUBLESHOOTING.md) | Common local failures, health curls, OTel gateway workaround |
| [OBSERVABILITY.md](../OBSERVABILITY.md) | Traces, metrics, dashboards |
| [docs/disaster-recovery.md](disaster-recovery.md) | Backups, restore drill, RPO/RTO |
| [docs/security-architecture.md](security-architecture.md) | mTLS, secrets, NetworkPolicy |
| [docs/authentication.md](authentication.md) | JWT rotation |
| [docs/dependency-upgrade.md](dependency-upgrade.md) | Held majors, Dependabot baseline |
| [docs/money-movement-recovery.md](money-movement-recovery.md) | Ledger / outbox recovery |
| [kubernetes/README.md](../kubernetes/README.md) | Cluster overlays and secrets |
| [AGENTS.md](../AGENTS.md) | PR base, version bumps, agent scope |

---

## 1. System overview

Polyglot banking stack for local development, Kubernetes, observability, and traffic isolation. Not a production bank: Compose and base Kubernetes Secrets are **dev-only**.

**Request path (typical):** browser → Next.js server routes (relative URLs) → `api-gateway` → backend services. Exceptions: frontend calls KYC and cards over gRPC (forwards `Authorization`); AI chat uses `AI_SERVICE_URL`. Notifications consume Kafka via the usual gateway HTTP surface for APIs that expose them.

| Piece | Role |
|---|---|
| `api-gateway` | Java / Spring Cloud Gateway: JWT, rate limits, routing |
| `user-service` | .NET: auth, JWT issuance |
| `accounts-service` | Java: accounts, balances, ledger gRPC `:9092` |
| `transactions-service` | Java: movements, outbox → Kafka, query gRPC `:9095` |
| `fraud-service` | Go gRPC (host `:8086` in Compose) |
| `kyc-service` / `cards-service` | Go gRPC `:8091` / `:8092` (+ Temporal for KYC) |
| `openbanking-service` | Go HTTP `:8097`, consent read API |
| `disputes-service` | Go: disputes + Temporal escalation |
| `notification-service` | Go: Kafka → Slack / SendGrid / Twilio (MongoDB) |
| `ai-service` / `ai-worker` | Python: chat + Temporal agents (`ai-banking`) |
| `knowledge-service` | Python: document vault + RAG/MCP |
| `payments-service` | Java, **optional** Compose/K8s payments overlays |
| `frontend` | Next.js 16 |
| `simulation-client` | Go traffic simulator, stack check, and HTTP and Kafka replay |

**Data / messaging:** one Postgres (`banking_app`, schema per service); MongoDB for notifications; Redpanda + Schema Registry (Avro by default under `contracts/avro/`).

**Observability:** OTLP → OpenTelemetry Collector → Jaeger + Prometheus; Grafana; Loki on Kubernetes.

**Contracts:** `contracts/` is source of truth (proto, Avro, OpenAPI). Generated code is checked in; CI diffs drift.

Environments (from [README.md](../README.md)):

| Environment | Includes |
|---|---|
| Default Compose | Core banking + workers + fixture AI + knowledge (RustFS) + Postgres/Redis/Redpanda/MongoDB + OTel stack |
| `make up-all` | Default + `docker-compose.mq.yml` + `docker-compose.payments.yml` |
| `docker-compose.analytics.yml` | Optional ClickHouse from Avro topics |
| Kubernetes base / local | Core + AI + notifications + simulation (no disputes workers by default) |
| Kubernetes full overlay | Base + disputes/statement/KYC/AI workers + Temporal |
| Payments overlays | Outbound AUD payments (Temporal, Artemis, settlement) |

Architecture narrative: [architecture site](https://dipjyotimetia.github.io/distributed-systems/) (`site/`), [architecture.md](../architecture.md).

---

## 2. Prerequisites

### Tooling (as used in CI / docs)

| Area | Version / tool (from CI or docs) |
|---|---|
| Java | JDK **25** (Gradle wrapper; `.github/actions/setup-java-gradle`) |
| Node | **26.13.1** (frontend / Playwright CI) |
| Go | From each service `go.mod` (CI caches fraud/notification/disputes/kyc/cards/openbanking) |
| .NET | **10.0.404** (`user-service` / `user-service-tests`) |
| Python | **3.15.2** via **uv** `0.13.9` for `ai-service` / `knowledge-service` |
| Docker / Compose | Required for the full stack, replay gate, perf, chaos, many integration tests |
| kubectl | Kubernetes overlays, `make k8s-*`, isolation script rendering |
| Make | Root `Makefile` |

Optional: `psql`, `promtool` (reliability workflow uses Prometheus image), Grafana k6 via pinned image (`make perf-pull`).

### Secrets and config

- Copy [`.env.example`](../.env.example) or [`.env.template`](../.env.template) to `.env` when running services outside Compose hostnames. Compose itself embeds many **dev-only** literals in `docker-compose.yml` (do not reuse in shared clusters).
- **`JWT_SECRET`** — required, no default in gateway / user-service; same value across verifiers. See [authentication.md](authentication.md).
- **`CUSTOMER_LOOKUP_SECRET`** — signs transactions-service's customer name lookups at user-service (≥32 bytes, **must differ** from `JWT_SECRET`). Optional: without it the payee name check answers "unavailable".
- **`MOVEMENT_SECRET`** — ledger HMAC (≥32 bytes), **must differ** from `JWT_SECRET`. Used by accounts / transactions / cards / payments-worker.
- mTLS: Compose starts `certs-init` (`scripts/certs/dev-ca.sh` path via `scripts/certs/`). Opt out with `MTLS_ENABLED=false` / `MTLS_SPRING_PROFILE=off` (see service CLAUDE.md files).
- Kubernetes: replace `kubernetes/base/configmaps/app-secrets.yaml` out of band; table of Secret keys in [kubernetes/README.md](../kubernetes/README.md#base-secrets-and-database-roles).
- Payments / MQ overlays need extra vars (`BANKING_MQ_APP_PASSWORD`, `BANKING_PAYMENTS_*`, optional SFTP — [iso20022-and-file-exchange.md](iso20022-and-file-exchange.md), [banking-journey-coverage.md](banking-journey-coverage.md)).

There is **no** checked-in production secret manager wiring applied by default; External Secrets overlay exists and is CI-checked (`scripts/check-external-secrets.py`).

---

## 3. Local setup and how to run

### Default stack

```bash
docker compose up -d
# or: make dev-up
```

| URL / port | What |
|---|---|
| http://localhost:3000 | Frontend |
| http://localhost:3001 | Grafana (`GF_SECURITY_ADMIN_PASSWORD=admin` in `.env.example`) |
| http://localhost:9090 | Prometheus |
| http://localhost:16686 | Jaeger |
| http://localhost:8080 | api-gateway |
| http://localhost:8081 | user-service (container still listens on 8080) |
| http://localhost:8082 / 8083 | accounts / transactions actuators |
| http://localhost:18082 | Schema Registry subjects (`redpanda:8081` on the Compose network) |
| Host 8086 / 8091 / 8092 | fraud / KYC / cards gRPC |

Register a user, sign in, create an account. Or run `scripts/demo/sample-customers.sh` once for three customers with six months of history (local stacks only). Demo scripts: `scripts/demo/walkthrough.sh`, `scripts/demo/failure-scenarios.sh`.

### Variants

```bash
make up-all          # + Artemis + payments overlays (needs overlay env vars)
make down-all
make sftp-dev-hostkey   # before COMPOSE_PROFILES=sftp (amd64 image only)
docker compose -f docker-compose.yml -f docker-compose.analytics.yml up -d
make perf-stack-up   # subset + performance overlay for k6
make chaos-compose   # Toxiproxy faults; needs a running Compose stack (docs/chaos-testing.md)
```

### Per-language local run (without full Compose)

```bash
# Java (repo root)
./gradlew :accounts-service:bootJar
./gradlew :accounts-service:bootRun
./gradlew :accounts-service:flywayMigrate   # needs FLYWAY_PASSWORD / DB

# Frontend
cd frontend && npm ci && npm run dev

# Go
cd backend/fraud-service && go test ./...   # or go run per that service's CLAUDE.md

# Python
cd backend/ai-service && uv sync && uv run pytest
cd backend/knowledge-service && uv sync && uv run pytest

# .NET
dotnet build backend/user-service
dotnet test backend/user-service-tests
```

Regenerate frontend gRPC stubs: `bash scripts/frontend-proto.sh` (pinned Buf / protoc-gen-es; see architecture.md).

### Kubernetes (summary)

```bash
kubectl apply -k kubernetes/overlays/local
kubectl apply -k kubernetes/observability
kubectl get pods -n banking-app
kubectl port-forward -n banking-app svc/banking-frontend 3000:80
# make k8s-deploy | observability-deploy | provider-isolation-deploy | k8s-status | k8s-cleanup
```

Wait for DB bootstrap: `kubectl -n banking-app wait --for=condition=complete job/banking-service-db-bootstrap-v2 --timeout=5m`.

`make test-deployment` / `test-e2e-k8s` are **legacy** (old service names); prefer frontend smoke curls against the current base ([kubernetes/CLAUDE.md](../kubernetes/CLAUDE.md)).

---

## 4. Build, test, lint

### Build

```bash
make build-backend      # ./gradlew bootJar
make build-frontend     # cd frontend && npm ci && npm run build
make build-all
make docker-build       # all SERVICES + frontend; REGISTRY/IMAGE_TAG from Makefile
make docker-build-versioned
```

Java Dockerfiles for accounts/api-gateway/payments/transactions use **repo root** as context.

### Test

```bash
make test-backend                 # ./gradlew test
make test-frontend                # npm ci && npm test --coverage --watchAll=false
make test-e2e                     # frontend/run-e2e.sh
cd frontend && npm run lint && npm run format:check
make replay-gate                  # SERVICE=api-gateway by default
make replay-gate SERVICE=accounts-service
make test-integration-temporal
make test-integration-simulation  # every simulated journey on a full stack
make test-integration-payments    # full payments stack
make perf-smoke                   # needs stack + Docker k6 image
make check-pqc
make check-reliability            # static SLO/chaos/backup/load asset checks
```

Go / Python / .NET: see README Testing table and each `backend/<svc>/CLAUDE.md`. Many DB/Temporal tests **skip silently** without the env vars those files document.

Offline replay suites: `tests/replay/services/` for api-gateway, user-service, accounts-service, transactions-service, notification-service, ai-service. Failure logs under `backend/<service>/replay-results/`.

Pre-commit hook (optional): `make install-git-hooks` → `.githooks` runs replay for changed services with suites (`SKIP_REPLAY=1` skips).

### Lint / static gates also in CI

- Frontend unit tests + coverage gate (`make test-frontend`)
- `./scripts/verify-frontend-isolation.sh` (NodePort only in `local`; SA token / RBAC rules)
- `bash tests/pqc/check-pqc-test.sh` + `bash scripts/check-pqc.sh`
- `uv run --no-project --with pyyaml==6.0.2 python scripts/check-external-secrets.py`
- `scripts/ci/test_otel_redaction.py`
- Contract drift / compat via `.github/workflows/workflow-proto.yml`
- Analytics DDL vs Avro + GitOps structure: `python3 -m unittest discover -s tests/analytics -v`

---

## 5. CI jobs and gates

### Required for merge: `ci-gate` (`.github/workflows/ci.yml`)

Branch protection should require **`ci-gate`**, which fails if any of these did not succeed:

| Job | What it checks |
|---|---|
| `test-backend` | `make test-backend` + env-gated Postgres movement/statement/GL tests |
| `test-frontend` | Frontend tests, isolation script, PQC, External Secrets check, OTel redaction |
| `test-user-service` | `dotnet test backend/user-service-tests` with Postgres |
| `test-go-services` | fraud, notification (+ Mongo), disputes (+ Temporal, coverage >80%), kyc, cards, openbanking |
| `test-python-services` | `uv sync --frozen && uv run pytest` for ai-service and knowledge-service |
| `test-payments-distributed` | Kafka / Temporal / Artemis payments tests (must not skip) |
| `replay-gate` | WireMock replay matrix over six services |
| `contract-drift` | Regenerated proto/OpenAPI/Avro clients + breaking checks (`workflow-proto.yml`) |
| `analytics-ddl-check` | ClickHouse DDL ↔ Avro + Argo/GitOps manifest tests |
| `e2e-test` | Playwright `playwright.config.ci.ts` |
| `build-and-push` | Docker build matrix (amd64, **no push** on PRs / `main`; multi-arch push on `master`/`develop`) |

Also on PRs/pushes: workflow `pr-base-guard.yml` — base must be `main` unless label `stacked`.

### Path / schedule workflows (not all required on every PR)

| Workflow | Trigger (summary) | Purpose |
|---|---|---|
| `pages.yml` | `site/**`, `docs/architecture/*.html`, workflow file | Build static site, link-check relative refs, deploy GitHub Pages on `main` |
| `temporal-integration.yml` | backend/frontend/contracts/database/simulator/compose/integration paths, schedule, dispatch | Banking Temporal journeys + browser session; every simulated journey |
| `hybrid-payments-acceptance.yml` | payments-related paths, schedule, dispatch | Payments acceptance |
| `reliability.yml` | reliability/SLO/chaos paths, nightly chaos, dispatch | `make check-reliability`, promtool, k6 inspect; optional live suites |
| `performance.yml` | weekly + dispatch | k6 smoke against Compose + perf overlay |

### Releases

- Default branch for development is **`main`**. Image **publish** + version sync (`update-k8s-manifests`) run on push to **`master`** only (auto patch bump of `VERSION` unless `VERSION` was already bumped; then `make update-*-version`).
- Do **not** hand-edit `frontend/package.json` / `simulation-client/package.json` versions or image tags under `kubernetes/base/deployments/` — CI syncs from `VERSION` ([AGENTS.md](../AGENTS.md#version-bump-policy)).
- Java PRs that change `backend/<svc>/` must bump `serviceVersion` in that service's `gradle.properties`.

---

## 6. Docs site (GitHub Pages) and publishing

**Live URL:** https://dipjyotimetia.github.io/distributed-systems/

**Source:** static HTML/CSS/JS under `site/`. Deploy also copies `docs/architecture/*.html` to `_site/diagrams/` and writes `.nojekyll`.

**Local assemble + link check** (same idea as `pages.yml`):

```bash
mkdir -p _site && cp -R site/. _site/
mkdir -p _site/diagrams && cp docs/architecture/*.html _site/diagrams/
touch _site/.nojekyll
python3 -m venv /tmp/banking-pages
/tmp/banking-pages/bin/python -m pip install --require-hashes -r scripts/pages-requirements.txt
/tmp/banking-pages/bin/python scripts/render-pages-docs.py _site
python3 scripts/check-pages.py _site  # Paths, duplicate IDs, and fragment targets
```

**Deploy:** push (or merge) to `main` changing `site/**` or architecture HTML → `pages` workflow `build` + `deploy` jobs (GitHub Pages environment). PRs only run build + link check.

Markdown under `docs/` (including this runbook) is **not** published by Pages unless linked from `site/` to GitHub blob URLs.

---

## 7. Operate and troubleshoot

### Health

```bash
docker compose ps
curl -fsS http://localhost:3000/api/v1/healthz
curl -fsS http://localhost:8080/actuator/health   # gateway
curl -fsS http://localhost:8082/actuator/health   # accounts
curl -fsS http://localhost:8083/actuator/health   # transactions
curl -fsS http://localhost:8081/actuator/health   # user-service
curl -fsS http://localhost:18082/subjects         # Schema Registry
```

More detail: [TROUBLESHOOTING.md](../TROUBLESHOOTING.md).

### Logs

```bash
docker compose logs -f api-gateway
make dev-logs
# Kubernetes:
make logs                 # kubectl logs -n banking-app -l app.kubernetes.io/name=banking-app
kubectl logs -n banking-app deploy/<name>
```

### Reset local state

```bash
make dev-down
make dev-reset            # down -v then up -d (wipes Compose volumes)
# or:
docker compose down -v && docker compose up -d
```

Postgres: schemas from `database/init/` on a **fresh** volume; Flyway from Java services; disputes via `disputes-schema` service ([database/README.md](../database/README.md)).

Manual dump (Compose has no scheduled backup):  
`docker compose exec postgres pg_dump -U postgres --format=custom banking_app > banking_app.dump`  
Restore drill: `make dr-restore-drill` ([disaster-recovery.md](disaster-recovery.md)).

### Common failures (pointers)

| Symptom | Where to look |
|---|---|
| Gateway exits on OTel `ContainerAttributes` | TROUBLESHOOTING “Gateway exits during OpenTelemetry startup” |
| 401s / JWT | Same `JWT_SECRET` / iss-aud; user-service up |
| Ledger / movement rejects | `MOVEMENT_SECRET` mismatch; mTLS client allowlists |
| Port conflicts | KYC owns host **8091**; Schema Registry host **18082** |
| Silent skipped tests | Missing `*_TEST_*` / `MICROSVC_*` / payments env vars in service CLAUDE.md |
| Replay gate fail | `backend/<svc>/replay-results/`; Docker + Postgres `:5432` |
| Image/tag drift on K8s | Re-sync from `VERSION` via release job; don't hand-edit tags |

---

## 8. Dependency and security upkeep

1. Review Dependabot PRs weekly (`.github/dependabot.yml`, Monday Australia/Sydney). Held majors and rationale: [dependency-upgrade.md](dependency-upgrade.md).
2. After JDK / Go / Node / OpenSSL base-image bumps: `make check-pqc` and negotiation tests listed in [post-quantum-cryptography.md](post-quantum-cryptography.md).
3. Keep `JWT_SECRET` ≠ `MOVEMENT_SECRET`; rotate JWT per [authentication.md](authentication.md).
4. Replace Kubernetes committed Secrets before any shared cluster; prefer External Secrets overlay when operating against Vault.
5. Contract changes: regenerate and commit generated code (`contracts/CLAUDE.md`); never hand-edit `gen/` / `generated/` / `frontend/src/gen/`.
6. Security model and known gaps: [security-architecture.md](security-architecture.md).

---

## 9. Routine checklists

### Contributor before a PR

- [ ] Scoped tests for touched services (see `.claude/skills/verify-change/SKILL.md`)
- [ ] Java `serviceVersion` bumped if `backend/<java-svc>/` changed
- [ ] Contracts regenerated if `contracts/` changed; `scripts/check-contract-drift.sh` when tools available
- [ ] No hand edits to frontend/simulation `package.json` versions or K8s image tags
- [ ] PR targets **`main`** (or `stacked` label + body note)
- [ ] `ci-gate` green

### Maintainer: merge / release

- [ ] `ci-gate` green; base is `main`
- [ ] After merge to `main`: Pages deploys only if `site/` (or architecture HTML) changed
- [ ] Image publish / VERSION sync: only when the **`master`** release path is used (see §5); confirm `VERSION` and manifests if that job runs
- [ ] Confirm `git merge-base --is-ancestor <merge-sha> origin/main` when verifying a change is on `main` ([AGENTS.md](../AGENTS.md))

### Maintainer: weekly / periodic

- [ ] Dependabot groups ([dependency-upgrade.md](dependency-upgrade.md))
- [ ] Skim scheduled Performance / Reliability / Temporal / payments workflow results
- [ ] Optional: `make check-reliability`, `make perf-smoke` against a local stack
- [ ] DR: apply `kubernetes/backup` only with real S3 credentials; run `make dr-restore-drill` with a dump when rehearsing restore

### Local stack smoke

- [ ] `docker compose up -d` (or `make dev-up`)
- [ ] Health curls in §7
- [ ] Sign-in + create account via http://localhost:3000
- [ ] Optional: `scripts/demo/walkthrough.sh`

---

## 10. Open questions / gaps

Documented limitations and things this runbook does **not** invent answers for:

1. **`main` vs `master` release path.** Development merges to `main`; GHCR publish and `update-k8s-manifests` are gated on `master`. How/when `master` is updated relative to `main` is not fully spelled out in-repo beyond AGENTS/CI comments — treat as an operational convention to confirm with the maintainer.
2. **`.env.example` still sets `NEXT_PUBLIC_API_URL`**, while project guidance says the frontend uses relative URLs only / no `NEXT_PUBLIC_API_URL`. Prefer Compose + server routes; treat the example var as potentially stale.
3. **Compose has no scheduled backups**; Mongo/Kafka RPO depends on volumes and optional `kubernetes/backup` (not applied by default overlays). See disaster-recovery.md.
4. **WAL / 15-minute RPO** and some maturity items (Temporal metrics for SLO alerts, full ISO XSD validation, etc.) are design targets, not implemented — see site maturity chapter and disaster-recovery.md.
5. **Legacy K8s E2E targets** (`make test-deployment`, `test-e2e-k8s`) use old service names; do not treat them as the current smoke path.
6. **Payments / SFTP / Artemis** require extra env and (for SFTP) amd64-only image + `make sftp-dev-hostkey`; exact production-like secret inventory lives across banking-journey-coverage and iso20022 docs rather than one checklist.
7. **External Secrets / Vault** overlays are rendered and CI-checked but not claimed as applied to a live shared cluster in maturity notes.
8. **Tooling on contributor machines** may lag CI pins (JDK 25, Node 26, uv, Docker). Commands that need Docker, kubectl, or JDK 25 will fail or skip on under-provisioned hosts — CI remains the authority for merge.

### Notable risks (from review)

- Dev JWT / movement secrets are literals in Compose and base K8s manifests; unsafe if those manifests are used unchanged on a shared cluster.
- Ledger trust is HMAC (+ mTLS in Compose); NetworkPolicies cover a subset of services.
- Silent test skips without env vars can produce false confidence if you only run local unit suites.
- Replay and many integration/perf/chaos paths require Docker; without it you cannot reproduce those CI legs locally.
