# Banking Application Implementation Plan

The completed phases record delivery milestones. See the [README](README.md) for current deployment support and [architecture.md](architecture.md) for the runtime topology.

## Shipped since Phase 9

These capabilities landed after the numbered Phase 9 checklist and are part of the current product:

- **KYC and cards** — Go gRPC services (`:8091` / `:8092`), frontend Buf clients, mTLS (default in Compose)
- **Disputes** — intake API, Temporal escalation/investigation, operator HITL, transactions query gRPC
- **Avro event pipeline** — Confluent Avro via Schema Registry for `transaction-events`, `payment-events.v1`, `movement-lifecycle-v1`
- **Financial outbox hardening** — leased claims (`claimed_until` + `claim_token`) so replicas never send the same transactions row concurrently, poison-row quarantine (`failed_at`), published-row retention for transactions and payments Kafka relays
- **Temporal workers** — disputes, statement exports, KYC review, AI banking agent (payments worker on overlay)
- **Internal gRPC mesh** — accounts ledger `:9092`, transactions query `:9095`, dispute research proto
- **Optional payments** — Compose/K8s overlays with Artemis clearing and reconciliation
- **Provider isolation** — `kubernetes/overlays/provider-isolation` with first-party `provider-fixtures` (Speedscale removed)
- **Offline replay** — WireMock request suites under `tests/replay/` for api-gateway and user-service CI gates
- **Design-review fixes** — balance overwrite restricted to `ROLE_ADMIN`; KYC workflow starts leased and retried; ledger movement key separated from the JWT key; least-privilege Postgres roles for kyc and cards; gateway circuit breakers, budgeted timeouts and GET-only retries; exact public-route matching. Open items are listed on the site's trade-offs page.
- **Knowledge vault** — `knowledge-service` document store + fixture embeddings, AI `search_knowledge` / `get_document_excerpt` tools, thin MCP stdio server

## Phase 1: Project Setup & Infrastructure ✅ COMPLETED
- [x] Create monorepo structure with backend services, frontend, and infrastructure directories
- [x] Set up PostgreSQL with separate schemas for each microservice
- [x] Configure Docker Compose environment with logging and health checks

## Phase 2: Backend Services Development ✅ COMPLETED
- [x] Implement the core identity, accounts, transactions, and gateway services
- [x] Add JWT authentication, database persistence, and initial OpenTelemetry instrumentation
- [x] Create service test suites

## Phase 3: Frontend Development ✅ COMPLETED
- [x] Build Next.js frontend with TypeScript and authentication context
- [x] Implement responsive UI components for all banking operations
- [x] Integrate with backend APIs using comprehensive error handling

## Phase 4: Testing (coverage target open)
- [x] Complete backend testing suite (unit, integration, API tests)
- [x] Frontend testing with Jest, React Testing Library, and Playwright E2E tests
- [ ] Verify the repository’s >80% coverage target across all services
- [x] **Backend Test Fixes**: Resolved JWT configuration issues in accounts-service by removing OAuth2 resource server configuration and using consistent custom JWT filter approach across all services

## Phase 5: Observability & Monitoring ✅ COMPLETED
- [x] Deploy and configure a robust OpenTelemetry instrumentation across all services
- [x] Set up Jaeger, Prometheus, and Grafana monitoring stack
- [x] Configure and verify distributed tracing and custom business metrics

## Phase 6: Containerization ✅ COMPLETED
- [x] Create optimized Docker images with multi-stage builds and security hardening
- [x] Refactor API endpoints for consistent resource-based structure
- [x] Validate containerized environment with comprehensive integration testing

## Phase 7: Kubernetes Development & Testing ✅ COMPLETED
- [x] Create Kubernetes manifests with RBAC, ConfigMaps, and Secrets
- [x] Deploy and debug full stack on minikube with automated scripts
- [x] Build comprehensive E2E test client validating core authentication workflows

## Phase 8: CI/CD Pipeline & Production Readiness ✅ COMPLETED
- [x] Set up GitHub Actions for automated building and testing with multi-architecture Docker images (ARM/AMD)
- [x] Configure Docker image registry with proper tagging, versioning, and optimize Spring Boot startup times
- [x] Simplify API Gateway routing architecture by eliminating complex path rewriting and implementing transparent proxy pattern

## Phase 9: Observability & CI/CD Finalization ✅ COMPLETED
- [x] OpenTelemetry pure implementation (disabled Speedscale dependency)
- [x] Clean trace filtering removing health check noise
- [x] Fixed frontend CI test failures (Jest/Playwright separation)
- [x] Standardized OTel configuration across all services
- [x] E2E testing framework with Playwright
- [x] **Fixed Cross-Application Trace Propagation**: Resolved issues preventing trace IDs from propagating between pods by:
  - [x] Fixed frontend trace context generation using proper W3C Trace Context format
  - [x] Added Spring Cloud Gateway trace propagation configuration with TraceIdInjectionFilter
  - [x] Updated RestTemplate configurations in backend services to use RestTemplateBuilder for automatic trace propagation
  - [x] Standardized OpenTelemetry endpoints across all services (using otel-collector)
  - [x] Created trace propagation filter for API Gateway to ensure proper header forwarding
  - [x] Added comprehensive trace propagation test script to verify end-to-end tracing

## Phase 10: Production Enhancement & Security
- [ ] **Production Kubernetes Deployment**
  - [ ] Deploy to production cluster with SSL/TLS and ingress
  - [ ] Production monitoring, backup, and disaster recovery
    - [x] Nightly Postgres (incl. Temporal databases) and MongoDB backup CronJobs with retention (`kubernetes/backup`)
    - [x] Restore drill with ledger integrity checks (`scripts/dr/restore-drill.sh`) and RPO/RTO targets (`docs/disaster-recovery.md`)
    - [ ] Backup storage, WAL archiving and a scheduled restore drill running in the production cluster
- [ ] **Security Hardening**
  - [x] Separate ledger movement signing key; least-privilege Postgres roles for kyc and cards
  - [x] Gateway circuit breakers, budgeted timeouts, idempotent-only retries
  - [x] Service-to-service authentication: mTLS on by default in Compose (`certs-init` dev CA, per-service leaf certs, client-identity allowlists on fraud/kyc/cards), Kubernetes NetworkPolicy default-deny for those pods plus a Linkerd mesh option ([docs/security-architecture.md](docs/security-architecture.md))
  - [x] External Secrets Operator + Vault component for JWT, movement and database secrets; OTel Collector and Java log PII redaction; cards-service PCI scope boundary documented and guarded by a test
  - [x] mTLS for the ledger gRPC hop (accounts-service :9092), on by default in Compose (`MTLS_ALLOWED_CLIENTS=transactions-service,cards-service,payments-worker`)
  - [ ] Production CA/short-lived certificates, egress NetworkPolicies
  - [x] Rate limiting and CORS hardening (Redis per-user and per-IP limits, 429 problem+json, explicit CORS origins; see `docs/authentication.md`)
  - [x] JWT improvements (refresh tokens with rotation and reuse detection, `kid` and previous-key verification in user-service and the gateway; other services still verify with `JWT_SECRET` only)
  - [x] Security headers and input validation (gateway and Next.js headers, CSP, body size limits, registration rules)
  - [ ] Post-quantum readiness: hybrid ML-KEM key exchange on every TLS/SSH hop, 256-bit symmetric key floors, PQ-ready PKI ([docs/post-quantum-cryptography.md](docs/post-quantum-cryptography.md))
- [ ] **Observability Fine-tuning**
  - [ ] Custom business metrics and Grafana dashboards
  - [x] Performance monitoring and alerting: SLOs, recording rules, multi-window burn-rate alerts and a Banking SLOs dashboard (`docs/slos.md`)

## Phase 11: Advanced Features & Documentation
- [x] Enhanced banking features (account types, transaction categories)
  - `GET /api/v1/accounts/products` publishes the interest rates and monthly fees the end-of-day batch posts, and accounts carry a customer nickname.
  - Transactions store an ISO 18245 merchant category, a spending category and an optional counterparty. Customers can recategorise. `GET /api/v1/transactions/spending` splits completed withdrawals, deposits and internal transfers by category and currency.
- [ ] Performance optimizations (caching, database tuning)
- [ ] API documentation and security audit
- [ ] Load testing and production validation
  - [x] k6 load tests with SLO thresholds (`make perf-slo`, `PROFILE=load`) and chaos experiments (`make chaos-compose`, `kubernetes/chaos`)
  - [ ] Run the load and chaos suites against the production cluster and record the results

## Phase 12: Platform depth

Tick each bullet when its work package is merged to `main`. Sub-bullets describe the scope.

- [x] Double-entry general ledger and end-of-day batch (`accounts-service` `ledger/`: `GeneralLedger`, EOD runs, trial balance and reconciliation)
- [x] Limits and FX (`transactions-service` `limits/`, FX quotes and cross-currency movements)
- [x] ISO 20022 and SFTP (`payments-service` `iso20022/` pain.001, pacs.008, camt.053 and `sftp/`)
- [x] Refresh tokens, rate limiting and security headers (see Phase 10 Security Hardening)
- [x] Default mTLS, NetworkPolicies, External Secrets, PII redaction and PCI scoping (see Phase 10 Security Hardening; production CA and egress policies are still open there)
- [x] Audit log and four-eyes approval (kyc-service audit API, disputes audit log and four-eyes resolution)
- [x] k6 load tests, chaos tests, SLOs and disaster-recovery drills (`tests/performance/k6`, `tests/chaos`, `kubernetes/chaos`, `docs/slos.md`, `scripts/dr/restore-drill.sh`)
- [x] GitOps, canary delivery and analytics
  - Argo CD AppProjects and Applications under `kubernetes/gitops/` (sync waves, automated non-prod, manual prod-like)
  - Argo Rollouts canary (25/50/100 by replica count with canary-pod Prometheus analysis) for api-gateway and transactions-service: `kubernetes/components/progressive-delivery`, `kubernetes/overlays/canary`
  - ClickHouse analytics fed from the Avro topics: `docker-compose.analytics.yml`, `kubernetes/overlays/analytics`, DDL in `config/clickhouse/init` with an offline drift test in `tests/analytics`
  - `docs/sagas.md` (orchestration vs choreography, compensation paths)
  - Schema Registry host port moved to `18082` so it no longer clashes with user-service on `8081`

## Success Criteria

### Development & Testing (Phases 1-9) — open items unchecked
- [x] All services running and communicating properly
- [x] Users can register, login, and manage accounts
- [x] Full observability with tracing and metrics
- [x] All tests passing (unit, integration, E2E)
- [x] JWT authentication on every service except user-service
- [ ] HTTPS/TLS at the edge and complete input validation (open: see Phase 10 "Deploy to production cluster with SSL/TLS and ingress" and "Security headers and input validation")
- [x] Kubernetes manifests created and tested on minikube/Colima
- [x] CI/CD pipeline operational with image registry
- [ ] Validate production readiness against the remaining deployment and security work
- [x] **OpenTelemetry tracing fully functional** with pure implementation (no Speedscale dependency)
- [x] **Clean trace filtering** removing health check noise while preserving business transaction visibility

### Production Deployment (Phases 10-11)
- [ ] Application deployed to production Kubernetes with security hardening
- [ ] Production monitoring, performance optimization, and security audit complete
- [ ] Advanced features and load testing validated
