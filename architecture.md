# System Architecture & Traffic Flow

A guided, illustrated version of this document is published at
<https://dipjyotimetia.github.io/distributed-systems/> (source in [`site/`](site/)).
Interactive Archify diagrams (a historical snapshot of the original transfer path) are
under [`docs/architecture/`](docs/architecture/).

## Local Development with Colima

The `kubernetes/overlays/local/` overlay uses the same base manifests and namespace (`banking-app`) as the default stack. It does not override container images; services use the published images from the base manifests (e.g. `ghcr.io/dipjyotimetia/distributed-systems/...`).

To run against images built locally (e.g. `localhost:5000/...`), build and tag images, run a local registry if needed, then patch deployments or use `kubectl set image` to point at your registry.

```bash
# Example: deploy the local overlay (same images as base unless you patch)
kubectl apply -k kubernetes/overlays/local/

# Optional: local registry for custom tags (tag matches root VERSION)
docker run -d -p 5000:5000 --name registry registry:2
docker tag ghcr.io/dipjyotimetia/distributed-systems/frontend:v1.4.139 localhost:5000/frontend:v1.4.139
docker push localhost:5000/frontend:v1.4.139
```

## Traffic Flow Design
Browser banking requests flow through the frontend server. The AI chat proxy uses `AI_SERVICE_URL` to call AI service directly. Durable agent mode (`mode=agent`) starts Temporal workflows on the `ai-banking` task queue (LiteLLM activity, post-LLM guardrails, read-only banking tools, claim-check for large conversation history). Dispute investigation can start `disputeResearchV1` on that queue; the AI draft is stored on `disputes.cases.ai_draft` and signals `caseChangedV1` for operator HITL.

Three further agents run on the same queue, and in none of them does the model hold authority ([design](docs/specs/ai-agents/design.md)):

- **Mandate-bound agent payments (`agentPaymentV1`).** A customer grants the agent a signed, revocable mandate (payees, caps, uses, expiry, step-up threshold) stored in transactions-service. The agent's only write tool is `propose_payment`, which starts a child workflow. That workflow pre-checks the mandate, waits for customer step-up confirmation above the threshold, and pays through `POST /api/v1/transactions/mandates/{id}/payments`. transactions-service reserves the mandate allowance under a row lock, runs the normal transfer path (fraud, limits, holds, outbox, idempotency), then settles or releases the reservation.
- **Held-transfer review (`heldTransferReviewV1`).** ai-worker consumes `transaction-events` and, for each `HELD` record, fetches review context with a short-lived internal reviewer token (`AI_REVIEWER_INTERNAL_SECRET`). Risk and recommendation come from deterministic indicators; the model only writes the summary. The advisory review is stored next to the held transfer for the operator, and the agent never releases or rejects.
- **Ops incident triage (`opsIncidentTriageV1`).** Prometheus → Alertmanager → `POST /api/v1/ops/alerts` on ai-service. The workflow gathers read-only evidence from fixed Prometheus, Jaeger and Loki query templates and writes an incident brief with suggested (never executed) runbook steps.

```
Client → Frontend Service → API Gateway → Backend Services
```

`contracts/proto/` is the protobuf contract for gRPC APIs, next to the OpenAPI files in `contracts/openapi/`. KYC is `contracts/proto/kyc/kyc.proto` and cards is `contracts/proto/cards/cards.proto`. `scripts/frontend-proto.sh` writes the checked-in TypeScript under `frontend/src/gen` with Buf 1.75.0 and `protoc-gen-es` 2.17.0. Next.js route handlers import those stubs and call the Go servers with the gRPC protocol. The browser uses the HTTP routes. Those routes forward the incoming `Authorization` header as gRPC metadata.

`openbanking-service` (Go, HTTP `:8097`, own `openbanking` schema) is the consent-based third-party read API: customers grant and revoke consents, recipients read accounts and transactions from CDR-shaped endpoints, and the service fetches the data from accounts-service and transactions-service over HTTP with a one-minute read-only token for the consenting customer, signed with a key (`OPENBANKING_INTERNAL_SECRET`) that those services accept only for allowlisted GETs (see [docs/open-banking.md](docs/open-banking.md)).

Kafka event shapes live under [`contracts/avro/`](contracts/avro/README.md) (not protobuf). Producers and notification-service use Confluent wire-format Avro via Redpanda Schema Registry (`SCHEMA_REGISTRY_URL`, default `http://banking-kafka:8081`).

KYC stores the case and starts a Temporal review on the `kyc-review` task queue. Cards calls `fraud-service` over gRPC and the accounts ledger over gRPC (`ACCOUNTS_GRPC_ADDRESS`, default `accounts-service:9092`) before it issues a card. Mutual TLS is on by default in Compose for the gRPC servers of the accounts ledger (`:9092`, callers transactions-service, cards-service and payments-worker), fraud, KYC and cards, and their callers (the `certs-init` service issues a dev CA and leaf certificates); see [docs/security-architecture.md](docs/security-architecture.md).

## Application services and infrastructure

See the [deployment matrix](README.md#quick-start) for which services each environment runs.

The application backend services are `api-gateway`, `user-service`,
`accounts-service`, `transactions-service`, `fraud-service`,
`kyc-service`, `cards-service`, `notification-service`,
`disputes-service`, `openbanking-service`, `ai-service`, `knowledge-service`,
and the optional `payments-service`. Knowledge-service owns document blobs (RustFS/S3 or local)
plus metadata/embeddings for RAG and MCP. MongoDB provides infrastructure
for notification event storage. Redpanda carries `transaction-events`,
`payment-events.v1`, and `movement-lifecycle-v1` (Confluent Avro via Schema
Registry by default; set `KAFKA_VALUE_FORMAT=json` for UTF-8 JSON). Schemas and
codegen are documented in [`contracts/avro/README.md`](contracts/avro/README.md).
PostgreSQL stores identity, account, transaction, dispute, and payment data.

```mermaid
flowchart LR
  tx[transactions-service] -->|outbox| te[transaction-events]
  tx -->|outbox| ml[movement-lifecycle-v1]
  pay[payments-service] -->|outbox| pe[payment-events.v1]
  te --> notif[notification-service]
  te --> aiw[ai-worker held-transfer review]
  pe --> notif
  ml --> future[external consumers]
  tx & pay & notif -.-> sr[(Schema Registry)]
```

Local Compose uses one PostgreSQL database with a schema per service
(`user_service`, `accounts_service`, `transactions_service`, `payments`,
`disputes`, `kyc`, `cards`, `openbanking`, `knowledge_service`). That is a demo shortcut.
Each service connects with its own Postgres role; `kyc_service_user` and
`cards_service_user` own only their schema and are created by the `kyc-schema`
/ `cards-schema` Compose services and the `banking-service-db-bootstrap-v2`
Kubernetes Job. A new service should treat its schema as private and should
not read another service's tables.

Completed ledger movements record an `Idempotency-Key` when the client sends
one, and write `transaction-events` through `transactions_service.event_outbox`
in the same database transaction as the ledger row. The outbox publisher leases
one row at a time (`claimed_until` + `claim_token`, Kafka I/O outside the claim
transaction) so replicas never publish the same row concurrently, quarantines poison payloads after repeated failures
(`failed_at`), and deletes published/quarantined rows after a retention window.
`movement-lifecycle-v1` remains for external consumers (dedupe by `eventId`);
notification-service consumes `transaction-events` and, on the payments overlay,
`payment-events.v1`; ai-worker consumes `transaction-events` for held-transfer
review; on the analytics overlay ClickHouse reads all three topics. Fraud screening fails open unless `FRAUD_FAIL_OPEN=false`.
The gateway fault filter stays off unless `FAULT_INJECTION_RATE` is set above
zero. Default Compose runs `ai-service` in fixture mode so chat does not call
live LLM providers. `payments-service` stays on the Artemis and payments Compose
overlays.

Each business route in the gateway has its own Resilience4j circuit breaker
(`gateway.resilience.*` in `backend/api-gateway/src/main/resources/application.yml`).
Connect timeout is 2 s and response timeout 10 s, with 25 s for synchronous
statement exports/downloads and knowledge uploads and 20 s for payments, all
under the frontend's 30 s client timeout. Only GET and HEAD are retried (twice,
with backoff, on connect errors and 502/503/504); writes are never retried by
the gateway because only the caller's `Idempotency-Key` makes a resend safe.
Connect errors, timeouts and 502/503/504 count as breaker failures; 4xx and 500
pass through. Failures come back as `application/problem+json` (503
`UPSTREAM_UNAVAILABLE` or 504 `UPSTREAM_TIMEOUT`), and breaker state is exported
as `resilience4j_circuitbreaker_*` metrics on `/actuator/prometheus`. Public
user routes are matched exactly after path normalisation.

### Internal gRPC and Temporal workers

| Contract | Default address | Callers |
|---|---|---|
| Accounts ledger (`contracts/proto/ledger/ledger.proto`) | `accounts-service:9092` (mTLS) | transactions-service, cards-service, payments-worker |
| Transactions query (`contracts/proto/transactions/query.proto`) | `transactions-service:9095` | disputes-service |
| Dispute research (`contracts/proto/disputes/research.proto`) | disputes research port | ai-worker / dispute research path |
| KYC / cards / fraud | `:8091` / `:8092` / h2c `:8080` | frontend (KYC/cards), cards→fraud, transactions→fraud |

Local Compose shares one Temporal development server (SQLite on a named
volume). Task queues and workers:

| Queue | Worker process |
|---|---|
| `disputes-escalation` | `disputes-worker` |
| `accounts-statement-exports` | `statement-worker` (accounts-service image) |
| `kyc-review` | `kyc-worker` |
| `ai-banking` | `ai-worker` |
| payments queues | `payments-worker` (payments overlay only) |

The disputes API verifies transfer eligibility over transactions query gRPC
(`TRANSACTIONS_GRPC_ADDRESS`) using the caller's JWT. PostgreSQL stores the
case and workflow start together. Evidence requests, responses, and
resolutions update the case and its signal outbox atomically. The
investigation workflow carries only the case ID and revision, and reloads
deadlines and status through an activity. The legacy escalation workflow
stays registered, and both escalation paths guard against changing resolved
cases.

Accounts-service stores statement jobs and workflow starts together in
PostgreSQL. A separate Java process runs export workflows on a dedicated task
queue. Activity results carry the expiry timestamp, while the generated
JSON stays in PostgreSQL. Downloads check ownership and expiry on each call.

### General ledger and end-of-day (accounts-service)

Every balance change in accounts-service also writes a balanced, append-only
double-entry journal in the same database transaction as the account posting.
Customer accounts are the sub-ledger of a `CUSTOMER_DEPOSITS` liability control
account; opening deposits and one-sided payments settle against a clearing/nostro
account, admin balance overwrites against suspense, and interest and fees against
interest-expense and fee-income. Postgres enforces the invariants (deferred
balance trigger per currency, append-only triggers), and a reconciliation check
compares `accounts.balance` with the journal and exports drift as a metric. An
idempotent, restartable end-of-day batch (admin endpoint or optional cron)
accrues daily interest, posts it with the monthly maintenance fee on the last
business day of the month, and snapshots balances. Details:
[`docs/general-ledger.md`](docs/general-ledger.md).

## Architecture Principles

- **Frontend as Proxy**: Frontend contains Next.js API routes that proxy requests to the API Gateway
- **Server-Side Communication**: Backend communication uses internal Kubernetes service URLs (e.g., `http://api-gateway:8080`)
- **Relative Client URLs**: Frontend client code uses relative URLs (`/api/v1/users/login`) that route to Next.js API handlers
- **Environment Agnostic**: No hardcoded URLs in client-side code, eliminating `NEXT_PUBLIC_API_URL` configuration issues

## Benefits

- Simplified client configuration (no environment-specific URLs)
- Proper separation of concerns between client and server
- Security through single entry point
- Consistent request/response handling and logging

## Observability

Compose and Kubernetes both export through the OpenTelemetry Collector, which
filters actuator and Spring Security noise before Jaeger. Compose uses
[`config/otel-collector.yaml`](config/otel-collector.yaml); Kubernetes uses
[`kubernetes/observability/otel-collector.yaml`](kubernetes/observability/otel-collector.yaml).
The frontend uses OTLP over HTTP/protobuf. Java services use OTLP over gRPC in
the supplied deployment configurations. See
[OTel trace data processing](OBSERVABILITY.md#opentelemetry-trace-data-processing)
for the pipeline and signal-specific configuration.

## Versioning and repository workflow

[AGENTS.md](AGENTS.md#version-bump-policy) defines release versioning and
repository conventions. [plan.md](plan.md) records delivery milestones and
remaining production work.
