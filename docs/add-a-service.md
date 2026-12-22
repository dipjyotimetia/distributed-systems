# Add a service

Use this when the playground needs another backend. Cards and KYC are Go gRPC services. Their mutual TLS is on by default in Compose (`certs-init`, `MTLS_*` variables; see [security-architecture.md](security-architecture.md)). `knowledge-service` is the Python FastAPI document vault + retrieval example (RustFS/S3, fixture embeddings, MCP via the official [python-sdk](https://github.com/modelcontextprotocol/python-sdk)). Python services use **uv** only (`pyproject.toml` + `uv.lock`, `uv sync` / `uv run` in Docker and CI — no pip/`requirements.txt`).

## 1. Code and contract

Put the service in `backend/<name>-service`. Register Java services in `settings.gradle.kts` and put each service version in its own `gradle.properties`. Bump that version when the pull request changes service code. Do not edit `frontend/package.json`, `simulation-client/package.json`, or Kubernetes image tags by hand. The CI release job syncs those from `VERSION` on push to `master`.

Publish the API before the handlers:

- HTTP: an OpenAPI 3 file under `contracts/openapi/`. Paths use the major version as the first API segment, `/api/v1/...`, which is the prefix the gateway forwards. Do not put a minor or patch number in the path. Service health is `/api/v1/health`. Spring services keep the framework probe at `/actuator/health`. Java services generate the server interface with the OpenAPI Generator Gradle plugin during `compileJava`. Go services check in `oapi-codegen` output, and .NET and Python check in their generated controllers. Callers use the generated client for that spec.
- gRPC: one protobuf file under `contracts/proto/`. Fraud is `contracts/proto/fraud/fraud.proto`, KYC is `contracts/proto/kyc/kyc.proto`, and cards is `contracts/proto/cards/cards.proto`. Internal service calls use `contracts/proto/ledger`, `contracts/proto/transactions`, and `contracts/proto/disputes`; those files are excluded from `contracts/proto/buf.gen.yaml` so the browser does not get stubs. `transactions-service` and `payments-service` compile the fraud and ledger files, so their image builds use the repository root as the Docker context. The checked-in Go stubs under `backend/fraud-service/gen` come from the same files. The frontend checks in Buf TypeScript under `frontend/src/gen/kyc` and `frontend/src/gen/cards`, produced by `scripts/frontend-proto.sh` (Buf 1.75.0 and `protoc-gen-es` 2.16.0). OpenAPI TypeScript clients live under `frontend/src/gen/openapi`. Regenerate the stubs in the same change as the proto or spec.
- Kafka: document the fields next to the producer. `transaction-events`, `payment-events.v1`, and `movement-lifecycle-v1` default to Confluent Avro (`SCHEMA_REGISTRY_URL`, `KAFKA_VALUE_FORMAT=avro`). Schemas live under `contracts/avro/`. Regenerate Go with `./scripts/avro-gen.sh` and Java via `./gradlew :transactions-service:generateAvroJava` (payments shares the same script). Java producers must trust `com.banking.events` for Avro 1.12.2+ (`SERIALIZABLE_PACKAGES` / `ClassSecurityValidator` — see `SchemaRegistryAvroEncoder`). Notification-service decodes with `github.com/twmb/avro` and `github.com/twmb/franz-go/pkg/sr` and still accepts legacy JSON. Set `KAFKA_VALUE_FORMAT=json` only when you need the old wire format.

## 2. Identity

Every service except `user-service` checks the caller JWT. Copy the filter style in `backend/accounts-service` or `backend/transactions-service`: read `Authorization: Bearer`, verify the JWT signing secret, and take the user id from the token. Do not trust a user id in the body.

The Next.js frontend is the browser's API. For an HTTP service, add a route under `frontend/src/app/api` that calls `API_GATEWAY_URL` and forwards `Authorization`, `Idempotency-Key`, and `traceparent`. Then add the gateway route in `GatewayConfig`. Business routes get a per-route circuit breaker and timeout from `gateway.resilience.*`; give the route a longer budget there only if it is legitimately slow, and keep it under the frontend's 30 s client timeout. KYC and cards routes call the generated gRPC clients in `frontend/src/lib/grpc/banking.ts` and forward `Authorization` as gRPC metadata.

## 3. Data

Compose runs one PostgreSQL database. Each service owns a schema (`user_service`, `accounts_service`, `transactions_service`, `payments`, `disputes`). That shared database is a demo shortcut, not a pattern to copy into production. Put migrations in the service and give it its own login role that owns only its schema, never the `postgres` superuser. `kubernetes/base/database/kyc-bootstrap.sql` and the `kyc-schema` Compose service show the pattern: a one-shot bootstrap creates the role and schema before the service starts. Do not query another service's tables.

If a write must be followed by a message or a workflow start, insert an outbox row in the same database transaction. `payments.outbox`, `disputes.workflow_outbox`, and `transactions_service.event_outbox` are the examples. Relays must not let two replicas send the same row at once: either hold the row lock until the downstream ack (`payments.outbox`) or lease the row with an expiry and owner token (`transactions_service.event_outbox`, see `docs/money-movement-recovery.md`). Mark published only after the ack, quarantine poison rows so the queue cannot stall, and retain published rows only for a bounded window. Money movement that a client may retry should store an `Idempotency-Key` and return the original result.

## 4. Local Compose

Add a service to `docker-compose.yml` on `banking-network` with a healthcheck. Point OpenTelemetry at the Compose collector (`otel-collector:4317` for gRPC, `otel-collector:4318` for HTTP). Set `OTEL_SERVICE_NAME`. Add a Prometheus scrape in `config/prometheus.yml`.

Default Compose should start without live third-party credentials. `ai-service` uses `AI_PROVIDER_MODE=fixture` for that reason. Optional brokers and workers stay in an overlay, the way Artemis and `payments-service` do.

Gateway fault injection is off unless `FAULT_INJECTION_RATE` is greater than zero.

## 5. Kubernetes and proof

Add a deployment and Service under `kubernetes/base`, then include them from the base kustomization. Reuse the app ConfigMap for OTel. Image tags are updated by CI.

Add a row to `docs/banking-journey-coverage.md` and a test that calls the frontend route. Unit tests stay next to the service. `make test-backend` and `make test-frontend` are the local gates.

## 6. Demo traffic

`simulation-client` has to cover every contract. Add each new operation to `simulation-client/internal/client/operations.go` and call it from a journey, or list it in `internal/journey/coverage.go` with the journeys that make the bank call it. A new Kafka topic goes in `internal/events`. `go test ./...` there fails until this is done. Give the journey a small traffic weight, or weight 0 and `OptIn` when it needs an overlay, as outbound payments do.
