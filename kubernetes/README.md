# Kubernetes deployment

Run these commands from the repository root with the target cluster selected.

| Configuration | Purpose |
|---|---|
| `kubernetes/base` | Application, PostgreSQL, Redis, MongoDB, Redpanda (broker + Schema Registry `:8081`) and simulation client |
| `kubernetes/overlays/local` | Base resources plus a frontend NodePort, using the published images |
| `kubernetes/observability` | Collector, Jaeger, Prometheus, Grafana and Loki |
| `kubernetes/overlays/provider-isolation` | Base and observability with `provider-fixtures` third-party mocks |
| `kubernetes/overlays/kafka-sasl` | [Redpanda SASL testing](overlays/kafka-sasl/README.md) |
| `kubernetes/overlays/canary` | Full overlay plus Argo Rollouts canaries for api-gateway and transactions-service ([GitOps README](gitops/README.md)) |
| `kubernetes/overlays/analytics` | Add-on: ClickHouse fed from the Avro Kafka topics (`kubectl apply -k kubernetes/overlays/analytics`; DDL in `config/clickhouse/init`; assumes plaintext Kafka, so not compatible with `kafka-sasl`) |
| `kubernetes/gitops` | Argo CD AppProjects, Applications and sync waves ([README](gitops/README.md)) |

The local and provider-isolation overlays omit the disputes service and both
Temporal workers. Use Compose or the [integration stack](../tests/integration/README.md)
for those journeys.

## Local overlay

```bash
kubectl kustomize kubernetes/overlays/local
kubectl apply -k kubernetes/overlays/local
kubectl apply -k kubernetes/observability
kubectl get pods -n banking-app
kubectl port-forward -n banking-app svc/banking-frontend 3000:80
```

Open <http://localhost:3000>. For direct gateway diagnostics, use
`kubectl port-forward -n banking-app svc/banking-gateway 8080:80`.
The observability stack supplies the collector targeted by the application.

For zero third-party egress, apply the provider-isolation overlay
(`make provider-isolation-deploy`). It deploys `provider-fixtures` and points
service URL env vars at that mock.

## Smoke testing

With the frontend port-forward running, check
`curl -fsS http://localhost:3000/api/v1/healthz` and exercise sign-in through the
frontend. The legacy test Job submitted by `make test-deployment` waits for
`api-gateway:80`, while the current base exposes `banking-gateway:80`. Use
the frontend smoke check for the current base.


## Base secrets and database roles

`kubernetes/base/configmaps/app-secrets.yaml` ships dev-only values. Replace
them out of band for any shared cluster.

| Secret | Keys | Used by |
| --- | --- | --- |
| `banking-jwt-secret` | JWT signing key | every service that validates customer tokens |
| `banking-movement-secret` | `MOVEMENT_SECRET` | accounts (verifies), transactions and cards (sign ledger movements); deliberately separate from the JWT key |
| `banking-db-credentials` | `user-service-password`, `accounts-service-password`, `transactions-service-password`, `knowledge-service-password` | those services (knowledge builds `DATABASE_URL` from it, so keep it URL-safe) and the bootstrap Job |
| `banking-service-db-credentials` | `kyc-password`, `cards-password`, `openbanking-password` | kyc-service, kyc-worker, cards-service, openbanking-service |
| `banking-knowledge-secret` | `internal-token` | knowledge-service, ai-service, ai-worker (no defaults in code) |
| `banking-ai-payload-secret` | `temporal-payload-key` (base64 of 32 bytes) | ai-service and ai-worker: AES key for Temporal payloads; generate with `openssl rand -base64 32` |
| `banking-sim-secret` | `SIM_USER_PASSWORD` | simulation-client and user-service (`SEED_SIM_USERS=true` seeds the `sim_user_*` accounts) |

To source these Secrets from Vault instead, apply `kubernetes/overlays/external-secrets`
(External Secrets Operator); to restrict who can reach fraud, kyc and cards, the base ships
NetworkPolicies and the full overlay carries a Linkerd injection annotation. See
[docs/security-architecture.md](../docs/security-architecture.md).

The `banking-service-db-bootstrap-v2` Job runs `database/core-roles-bootstrap.sql`
(user, accounts, transactions and knowledge roles), `database/kyc-bootstrap.sql`,
`database/cards-bootstrap.sql` and `database/openbanking-bootstrap.sql`. Each role gets
rights on its own schema only and no superuser, `CREATEDB` or `CREATEROLE` rights. Every
script creates its role if missing and then re-applies the password from the Secret, so
no password is a literal in a manifest and rotation works on an existing volume: change
the Secret (or Vault), re-run the Job (delete it and re-apply, or bump the `-vN` suffix,
since a Job's pod template is immutable) and restart the services. The Postgres init
ConfigMap only creates the schemas. Services that start before the Job finishes fail
authentication and are restarted until it has run.

```bash
kubectl -n banking-app wait --for=condition=complete job/banking-service-db-bootstrap-v2 --timeout=5m
```

Base Jobs carry `sidecar.istio.io/inject: "false"` (and the full overlay adds
`linkerd.io/inject: disabled`): a mesh sidecar never exits, so an injected Job would
never complete.

### Storage, disruption budgets and network policies

- Postgres, MongoDB (`banking-mongodb-data`), Redpanda (`banking-kafka-data`) and the
  knowledge blobs each use a ReadWriteOnce PVC, so those Deployments use the `Recreate`
  strategy. The payments overlays keep their older `banking-payment-kafka-data` claim for
  Redpanda and drop the base one.
- Redpanda runs with `auto_create_topics_enabled=true`; producers create their topics on
  first publish. Create topics explicitly (`rpk topic create ...`) before turning that off.
- `pod-disruption-budgets.yaml` gives the gateway, accounts and transactions
  `maxUnavailable: 1`. With the base's single replicas this documents intent without
  blocking node drains; raise replicas in an overlay for real drain-time availability
  (accounts stays at one: its `Recreate` strategy serialises general-ledger writers).
- NetworkPolicies (`network-policies/`): fraud, kyc and cards gRPC accept only their known
  callers; the accounts ledger gRPC port 9092 accepts only transactions and cards (the
  payments-shared overlay adds payments-worker) while its REST port stays open in-cluster;
  notification-service accepts only the gateway and the observability namespace.
- kyc-worker is not in the base. It only does work for Temporal workflows, and Temporal
  runs only in `overlays/full`, which adds the worker. The base kyc-service keeps
  serving without Temporal and skips workflow signals.

## Full banking overlay

`kubernetes/overlays/full` adds the disputes API and worker, the statement
worker, and Temporal backed by the existing PostgreSQL volume. Create the
namespace and provision the `banking-workflow-credentials` Secret before
applying the overlay. Use the same generated disputes password in the
`disputes-password` field and the `disputes-database-url` field. URL-encode
the password in the DSN.

| Secret key | Value |
| --- | --- |
| `temporal-password` | Password for the PostgreSQL `temporal` role |
| `disputes-password` | Password for the PostgreSQL `disputes_service_user` role |
| `disputes-database-url` | `postgres://disputes_service_user:<encoded-password>@banking-postgres:5432/banking_app?sslmode=disable` for local clusters |

The bootstrap Job creates the roles and disputes schema. Existing roles
keep their passwords, so credential rotation requires updating PostgreSQL
as well as the Secret. An optional `banking-workflow-config` ConfigMap key
`disputes-operator-ids` configures the comma-separated operator allowlist.
Further optional keys in that ConfigMap: `disputes-four-eyes-threshold-minor`
(a non-negative integer in minor units turns on four-eyes: a dispute resolution
needs a second operator when the transaction amount is at or above it, or unknown),
`disputes-four-eyes-currency` (the threshold's currency, default AUD; other
currencies always need a second operator) and `kyc-four-eyes-references` (comma-separated document
references whose KYC approval needs a second operator). Both are off when unset.
The audit hash chains in kyc-service and disputes-service are keyed by the
`banking-audit-secret` Secret (`hmac-key`, at least 32 bytes); replace the dev
value out-of-band. See `docs/audit-and-approvals.md`.

```bash
kubectl apply -k kubernetes/overlays/full
kubectl -n banking-app wait --for=condition=complete job/banking-workflow-bootstrap-v5 --timeout=5m
kubectl -n banking-app port-forward svc/banking-frontend 3000:80
```

The [journey overlay](testing/journeys/) runs the same workloads with
checkout-built images and synthetic provider fixtures. See the
[shared journey matrix](../docs/banking-journey-coverage.md#shared-deployment-checks)
for the assertions.

## Hybrid outbound payments

Use `overlays/payments-local` on an amd64 or ARM64 development cluster. It adds ActiveMQ Artemis with a persistent broker volume and separate persistent payment
and clearing databases. The application entry point is the frontend. The
MQ listener and PostgreSQL services remain cluster-internal.

Use `overlays/payments-shared` with a PostgreSQL-backed payments database and
an independent clearing database. Provision the `payments` and `clearing`
schemas with their respective application owners. Set `MQ_ADDRESS` to an Artemis CORE URL such as `tcp://broker:61616`.
The broker can run inside the cluster or externally. Use
`config/artemis/broker.xml` for the durable queue definitions. The
application quarantines invalid records on the third delivery. Configure
the TLS endpoint and JVM trust settings for a shared broker.

Provision the full overlay’s workflow credentials and the following
Secrets in the `banking-app` namespace.

| Secret | Required keys |
| --- | --- |
| `banking-payments-db` | `PAYMENTS_DB_URL`, `PAYMENTS_DB_USER`, `PAYMENTS_DB_PASSWORD` |
| `banking-clearing-db` | `CLEARING_DB_URL`, `CLEARING_DB_USER`, `CLEARING_DB_PASSWORD` |
| `banking-payment-movement` | `MOVEMENT_SECRET` shared by accounts, transactions, cards, and the payment worker (replaces the base `banking-movement-secret`) |
| `banking-payments-worker` | `PAYMENTS_COMPLIANCE_URL`, `PAYMENTS_COMPLIANCE_TOKEN` |
| `banking-payments-mq`, `banking-clearing-mq` | `MQ_PASSWORD`. For shared deployments also supply `MQ_ADDRESS` and `MQ_USERNAME` |
| `banking-settlement-writer`, `banking-settlement-reader` | `SETTLEMENT_BUCKET`, storage credentials or runtime credential configuration, and `SETTLEMENT_S3_ENDPOINT` for an S3-compatible endpoint |

To source these from Vault instead, add the `components/external-secrets` and
`components/external-secrets-payments` components (and `external-secrets-payments-sftp` with the SFTP overlay);
`overlays/payments-sftp-external-secrets` combines all three. See
[docs/security-architecture.md](../docs/security-architecture.md).

Use `jdbc:postgresql://banking-payments-postgres:5432/payments` and
`jdbc:postgresql://banking-clearing-postgres:5432/clearing` for the local
database URLs. The local overlay initializes both schemas through Flyway.
Set the cutoff and time zone consistently in `banking-payments-config`.
Set `PAYMENTS_OPERATOR_IDS` there to grant read-only access to reconciliation
discrepancies. Provision the `payment-events.v1` Redpanda topic before using
the worker. App config defaults `SCHEMA_REGISTRY_URL=http://banking-kafka:8081`
and `KAFKA_VALUE_FORMAT=avro` for Confluent Avro on `transaction-events`,
`payment-events.v1`, and `movement-lifecycle-v1` ([Avro contracts](../contracts/avro/README.md)).
Optional outbox knobs: `TRANSACTIONS_OUTBOX_MAX_ATTEMPTS`,
`TRANSACTIONS_OUTBOX_RETENTION_DAYS`, `PAYMENTS_OUTBOX_RETENTION_DAYS` (see
[money-movement recovery](../docs/money-movement-recovery.md)).

```bash
kubectl apply -k kubernetes/overlays/payments-local
kubectl -n banking-app port-forward svc/banking-frontend 3000:80
```

`overlays/payments-sftp` is `payments-local` plus an SFTP server, with the simulator delivering camt.053
statements and the reconciliation job polling them. Create the `banking-payments-sftp` Secret (`SFTP_PASSWORD`,
no `:`, and the pinned `SFTP_HOST_KEY_SHA256`) and the `banking-payments-sftp-hostkey` Secret (the server's private
host key) first; no key material is committed. The SFTP image digest is linux/amd64 only. See
[ISO 20022 and file exchange](../docs/iso20022-and-file-exchange.md).
