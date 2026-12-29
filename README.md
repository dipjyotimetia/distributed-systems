# Banking Application

Multi-language banking stack for local development, Kubernetes, observability, and traffic isolation. HTTP, gRPC, Kafka (Redpanda), PostgreSQL, MongoDB, and optional LLM providers.

## Quick start

```bash
docker compose up -d
open http://localhost:3000      # Frontend
open http://localhost:3001      # Grafana
open http://localhost:9090      # Prometheus
open http://localhost:16686     # Jaeger
```

Register a user, sign in, and create an account. Demo scripts:

| Script | What it covers |
|---|---|
| [`scripts/demo/walkthrough.sh`](scripts/demo/walkthrough.sh) | Transfer, dispute, statement, KYC, card, fixture AI chat |
| [`scripts/demo/sample-customers.sh`](scripts/demo/sample-customers.sh) | Adds three customers with six months of history: `mia.nguyen`, `priya.sharma` and `jack.oconnor`, password `Kookaburra7`. Run it once, on a local stack only, because the password is public |
| [`scripts/demo/failure-scenarios.sh`](scripts/demo/failure-scenarios.sh) | Kafka pause, fraud stop, Grafana outbox panel |
| [`scripts/certs/dev-ca.sh`](scripts/certs/dev-ca.sh) + `certs-init` in `docker-compose.yml` | Dev CA and leaf certificates; mTLS for the ledger, KYC, cards and fraud gRPC servers is on by default (`MTLS_ENABLED=false` / `MTLS_SPRING_PROFILE=off` opt out) |
| `docker-compose.analytics.yml` | Optional ClickHouse analytics fed from the Avro Kafka topics (`-f docker-compose.yml -f docker-compose.analytics.yml`; DDL in `config/clickhouse/init`) |

If the gateway exits on an OpenTelemetry `ContainerAttributes` error, see [TROUBLESHOOTING.md](TROUBLESHOOTING.md#gateway-exits-during-opentelemetry-startup).

### Environments

| Environment | Includes |
|---|---|
| Default Compose | Identity, accounts, transactions, fraud, KYC, cards, disputes, workers, fixture AI, knowledge vault (RustFS), Postgres, Redis, Redpanda, MongoDB, notifications, OTel/Jaeger/Prometheus/Grafana |
| Kubernetes base / local | Core banking + AI + notifications + simulation (no disputes workers by default) |
| Kubernetes full overlay | Base + disputes/statement/KYC/AI workers + Temporal |
| Payments overlay | Optional outbound AUD payments (Temporal, Artemis, settlement) |
| All-in-one (`make up-all`) | Default Compose + `docker-compose.mq.yml` + `docker-compose.payments.yml`; optional ISO 20022 / SFTP file exchange via the `sftp` profile (needs `make sftp-dev-hostkey`; the SFTP image is linux/amd64 only; [guide](docs/iso20022-and-file-exchange.md)) |
| Temporal integration | Isolated journey scenarios ([tests/integration/README.md](tests/integration/README.md)) |

Cluster setup: [kubernetes/README.md](kubernetes/README.md).

## Services

Guided tour: [the bank in pictures](https://dipjyotimetia.github.io/distributed-systems/tour.html), [architecture site](https://dipjyotimetia.github.io/distributed-systems/), [reader’s lab](https://dipjyotimetia.github.io/distributed-systems/start-here.html), and [Markdown library](https://dipjyotimetia.github.io/distributed-systems/reference/). Interactive diagrams: [`docs/architecture/`](docs/architecture/). Design notes: [`architecture.md`](architecture.md).

| Service | Stack | Role |
|---|---|---|
| `api-gateway` | Java / Spring Cloud Gateway | Edge routing, JWT, resilience |
| `user-service` | .NET | Auth and profiles |
| `accounts-service` | Java | Accounts, balances, ledger gRPC `:9092` |
| `transactions-service` | Java | Movements, outbox events, query gRPC `:9095` |
| `fraud-service` | Go gRPC `:8080` | Risk scoring |
| `kyc-service` | Go gRPC `:8091` | Identity review (+ Temporal worker) |
| `cards-service` | Go gRPC `:8092` | Virtual cards |
| `openbanking-service` | Go HTTP `:8097` | Consent-based third-party read API, CDR-style ([docs](docs/open-banking.md)) |
| `disputes-service` | Go | Dispute intake and Temporal escalation |
| `notification-service` | Go | Kafka → Slack / SendGrid / Twilio |
| `ai-service` / `ai-worker` | Python | Chat + Temporal banking agent, mandate-bound agent payments, held-transfer review agent, ops incident triage copilot ([spec](docs/specs/ai-agents/design.md)) |
| `knowledge-service` | Python | Document vault + retrieval (RAG/MCP) |
| `payments-service` | Java (overlay) | Outbound payments |
| `frontend` | Next.js 16 | UI and server proxy |
| `simulation-client` | Go | Simulates customers, partners and operators; records and replays HTTP and Kafka |

**Data / messaging:** PostgreSQL (schema per service), MongoDB (notifications), Redpanda + Schema Registry (Avro by default; see [`contracts/avro/`](contracts/avro/README.md)).

**Observability:** OTLP → OpenTelemetry Collector → Jaeger; Prometheus metrics; Loki on Kubernetes. Trace flow diagrams: [OBSERVABILITY.md](OBSERVABILITY.md#opentelemetry-trace-data-processing).

```mermaid
flowchart LR
  browser[Browser] --> frontend[frontend]
  frontend --> gateway[api-gateway]
  frontend -->|gRPC| kyc[kyc / cards]
  gateway --> users[user-service]
  gateway --> accounts[accounts-service]
  gateway --> tx[transactions-service]
  gateway --> disputes[disputes-service]
  tx -->|ledger gRPC| accounts
  tx -->|Avro outbox| kafka[(Redpanda)]
  kafka --> notif[notification-service]
```

Event topics, outbox quarantine/retention, and Schema Registry details: [`contracts/avro/README.md`](contracts/avro/README.md) and [`docs/money-movement-recovery.md`](docs/money-movement-recovery.md).

## Development

```bash
# Java (from repo root)
./gradlew :accounts-service:bootJar
./gradlew :accounts-service:bootRun
./gradlew :accounts-service:flywayMigrate   # needs FLYWAY_PASSWORD

# Frontend
cd frontend && npm ci && npm run dev

# Regenerate checked-in gRPC clients for the frontend
bash scripts/frontend-proto.sh
```

Contracts live under [`contracts/proto/`](contracts/proto/) and [`contracts/openapi/`](contracts/openapi/). PostgreSQL 18 → 19: [docs/postgresql-19-upgrade.md](docs/postgresql-19-upgrade.md).

### Local health checks

```bash
docker compose ps
curl -fsS http://localhost:3000/api/v1/healthz
curl -fsS http://localhost:8080/actuator/health   # gateway
curl -fsS http://localhost:8082/actuator/health   # accounts
curl -fsS http://localhost:8083/actuator/health   # transactions
```

Host port `8081` is user-service; the Schema Registry is published on host port `18082` (`curl http://localhost:18082/subjects`) and stays `redpanda:8081` inside the network. Fraud gRPC is on host `8086`; KYC `8091`; cards `8092`.

## Testing

Journey coverage matrix: [docs/banking-journey-coverage.md](docs/banking-journey-coverage.md).

```bash
./gradlew test                          # Java
cd backend/fraud-service && go test ./...
cd backend/ai-service && uv sync && uv run pytest
cd backend/knowledge-service && uv sync && uv run pytest
cd frontend && npm test && npm run test:e2e
make test-integration-temporal          # isolated Compose journeys
make test-integration-temporal-ui       # Temporal UI hold
make test-integration-simulation        # every simulated journey on a full stack
```

| Area | Guide |
|---|---|
| Integration / recovery | [tests/integration/README.md](tests/integration/README.md) |
| Outbound payments | [Compose](docs/banking-journey-coverage.md#activemq-artemis-development-components) · [K8s](kubernetes/README.md#hybrid-outbound-payments) · [acceptance](tests/integration/README.md#outbound-payment-acceptance) |
| Offline WireMock replay | [`tests/replay/`](tests/replay/) · `make replay-gate` |
| Performance (Grafana k6) | [`tests/performance/k6/`](tests/performance/k6/README.md) · `make perf-smoke` · weekly [workflow](.github/workflows/performance.yml) |
| Provider isolation (no third-party egress) | `make provider-isolation-deploy` · [overlay](kubernetes/overlays/provider-isolation/) |

## Versioning

- Global release: `VERSION` (`make version`, `make version-bump BUMP_TYPE=patch`)
- Java services: `backend/<service>/gradle.properties` (`serviceVersion`)
- Frontend / simulation / K8s image tags: synced by the CI release job on push to `master` (merges to the default `main` branch build images without publishing)

Policy: [AGENTS.md](AGENTS.md#version-bump-policy).

## Documentation

| Doc | Contents |
|---|---|
| [Architecture site](https://dipjyotimetia.github.io/distributed-systems/) | Illustrated guide to the design, patterns and trade-offs (source in [`site/`](site/)) |
| [architecture.md](architecture.md) | Runtime topology and design decisions |
| [docs/architecture/](docs/architecture/) | Interactive Archify diagrams (historical snapshot of the original transfer path) |
| [plan.md](plan.md) | Delivery milestones and remaining work |
| [OBSERVABILITY.md](OBSERVABILITY.md) | Tracing, metrics, dashboards |
| [TROUBLESHOOTING.md](TROUBLESHOOTING.md) | Debugging common local failures |
| [docs/RUNBOOK.md](docs/RUNBOOK.md) | Maintainer/contributor ops: setup, CI gates, Pages, release, checklists |
| [docs/add-a-service.md](docs/add-a-service.md) | Adding a service |
| [docs/security-architecture.md](docs/security-architecture.md) | Trust boundaries, mTLS, NetworkPolicy, secrets, PII redaction, PCI scope |
| [docs/money-movement-recovery.md](docs/money-movement-recovery.md) | Movements, outbox, recovery |
| [docs/slos.md](docs/slos.md) | SLOs, recording rules and burn-rate alerts |
| [docs/load-testing.md](docs/load-testing.md) | k6 suite overview and the SLO journeys (`make perf-slo`) |
| [docs/chaos-testing.md](docs/chaos-testing.md) | Toxiproxy and Chaos Mesh fault injection |
| [docs/disaster-recovery.md](docs/disaster-recovery.md) | Backups, restore drill, RPO/RTO |
| [docs/general-ledger.md](docs/general-ledger.md) | Double-entry ledger, reconciliation, end-of-day batch |
| [AGENTS.md](AGENTS.md) | Guidance for automated agents |
| [docs/dependency-upgrade.md](docs/dependency-upgrade.md) | Dependency baseline and held versions |
| [`renovate.json`](renovate.json) | Weekly grouped dependency updates |
