# Security architecture

How the playground protects service-to-service traffic, secrets, personal data and card data, and where
each control stops. Everything here is a local/demo baseline: the dev CA, the committed Secrets and the
Compose defaults are not production material (see [Known gaps](#known-gaps)).

## Trust boundaries

```
 browser ──HTTPS/cookie──▶ Next.js server routes ──JWT──▶ api-gateway ──JWT──▶ java services
 (untrusted)                  │  (frontend)                 (edge, JWT check)     accounts, transactions, user ...
                              │
                              ├─gRPC + mTLS + JWT──▶ kyc-service :8091   ─▶ Postgres kyc schema, Temporal
                              └─gRPC + mTLS + JWT──▶ cards-service :8092 ─▶ Postgres cards schema
                                                        │ gRPC + mTLS
                                                        ├──▶ kyc-service
                                                        └──▶ fraud-service :8080
 transactions-service ─gRPC + mTLS──▶ fraud-service
 payments-worker      ─gRPC + mTLS──▶ fraud-service            (payments overlay)
 transactions/cards   ─gRPC + mTLS + HMAC──▶ accounts-service ledger :9092 (MOVEMENT_SECRET)
 payments-worker      ─gRPC + mTLS + HMAC──▶ accounts-service ledger      (payments overlay)
```

| Boundary | Who may cross | Control |
|---|---|---|
| Internet to frontend / gateway | anyone | HTTPS at the ingress (production), JWT in an HttpOnly cookie, gateway JWT validation and rate limits |
| Frontend / cards to kyc, cards, fraud (gRPC) | named callers only | mutual TLS with a per-service certificate and a client-identity allowlist (Compose); NetworkPolicy and optional Linkerd mesh mTLS (Kubernetes) |
| Services to the ledger | named callers, signed movements only | mutual TLS with a client-identity allowlist, plus HMAC `MOVEMENT_SECRET` (at least 32 bytes), separate from `JWT_SECRET` |
| Service to its database | its own schema only | one Postgres role per service; never read another service's tables |
| Telemetry out of a service | scrubbed | OTel Collector attribute redaction, Java log masking |

Identity to end users is the JWT, forwarded as gRPC metadata. mTLS identifies the calling service, the JWT
identifies the customer. Both are required for kyc and cards.

## Mutual TLS for internal gRPC

### Compose (default on)

`docker compose up -d` now starts a one-shot **`certs-init`** service first. It is built from
[`scripts/certs/Dockerfile`](../scripts/certs/Dockerfile) (Alpine with openssl baked in, so no network at
run time; the base tag `alpine:3.25.1` matches the other images and is not digest-pinned) and runs
[`scripts/certs/dev-ca.sh`](../scripts/certs/dev-ca.sh).

- **Per-identity directories.** The public volume `mtls_certs` holds one directory per service containing
  `ca.crt`, `tls.crt` and `tls.key`. Each service mounts only its own directory at `/certs` through a
  Compose `volume.subpath`, so no service can read another's key. Every service uses the same paths:
  `MTLS_CA=/certs/ca.crt`, `MTLS_CERT=/certs/tls.crt`, `MTLS_KEY=/certs/tls.key`.
- **CA key isolation.** The CA key and serial file live in a separate volume, `mtls_ca`, mounted only by
  `certs-init`.
- **Ownership.** When run as root the script chowns each directory and key to the container's runtime uid
  and sets the key to 0600: fraud 10001, kyc/cards/payments-worker 65532, frontend/transactions 1001
  (from the Dockerfiles; change them in `DEV_CA_SERVICES` if an image changes its user). Run as non-root
  on a host (`sh scripts/certs/dev-ca.sh certs/dev`, git-ignored) it cannot chown and leaves keys 0644.
- **Idempotent and self-rotating.** A leaf is only (re)issued when missing, no longer verifying against the
  CA, or expiring within 30 days (leaves last 90 days). The CA (365 days) is kept until it expires within
  30 days, then the CA and every leaf are replaced in one run; services pick up new files on restart.
- Leaf identities (CN and SAN DNS name equal the service name; the SAN also lists the Kubernetes Service
  name such as `banking-fraud`): `fraud-service`, `kyc-service`, `cards-service`, `accounts-service`, `frontend`,
  `transactions-service`, `payments-worker`.
- Key algorithm: ECDSA P-256 by default (`DEV_CA_KEY_ALG`, also `rsa:3072` or `rsa:2048`). Changing it rotates the
  CA and every leaf on the next run, like an expiry.
- Rotate on demand: `docker compose down && docker volume rm <project>_mtls_certs <project>_mtls_ca && docker compose up -d`.

| Server | Port | `MTLS_ALLOWED_CLIENTS` |
|---|---|---|
| fraud-service | 8080 | `transactions-service,cards-service,payments-worker` |
| kyc-service | 8091 | `frontend,cards-service` |
| cards-service | 8092 | `frontend` |
| accounts-service (ledger) | 9092 | `transactions-service,cards-service,payments-worker` |

The Go servers (`backend/{fraud,kyc,cards}-service/internal/mtls`, three identical copies because each
service is its own module) use `tls.RequireAndVerifyClientCert` against `MTLS_CA`, minimum TLS 1.3 (hybrid post-quantum key exchange,
see [post-quantum-cryptography.md](post-quantum-cryptography.md)), and,
when `MTLS_ALLOWED_CLIENTS` is set, a `VerifyConnection` hook that rejects any client whose certificate CN or
DNS SAN is not listed. A certificate signed by the CA but off the list is refused during the handshake,
including on resumed sessions. With the variable empty, any CA-signed client is accepted.
With `MTLS_ENABLED=true` and missing or unreadable files the server fails to start rather than falling back.

Callers: the frontend (`frontend/src/lib/grpc/banking.ts`, Node `https` options), cards to fraud and kyc
(`mtls.DialOption`), transactions-service to fraud (Spring profile `mtls`,
`application-mtls.yml`, an SSL bundle with the service's certificate), payments-worker to fraud
(`FraudChannel`, gRPC `TlsChannelCredentials`). The server name used for verification is the service name,
which is a SAN on every leaf.

The accounts ledger server (`:9092`, `LedgerGrpcServer`/`LedgerMtls` in accounts-service) is mTLS under the
Spring profile `mtls`: TLS 1.3 only, client certificate required, and a server interceptor that rejects any
caller whose certificate CN or DNS SAN is not in `MTLS_ALLOWED_CLIENTS`. Unlike the Go servers, an empty
allowlist fails startup. Callers: transactions-service (SSL bundle `ledger-mtls` on the `accounts-ledger`
channel), cards-service (`mtls.DialOption("accounts-service")`) and payments-worker (`PaymentChecks`, same
credentials as `FraudChannel`). The HMAC movement signature is unchanged: TLS protects the wire, the signature
authorises the movement.

**Opt-out** (tests or debugging only): `MTLS_ENABLED=false MTLS_SPRING_PROFILE=off docker compose up -d`.
The first variable switches the Go, Node and payments clients and servers to plaintext, the second drops the
Spring `mtls` profile from transactions-service. Servers log a warning at startup when mTLS is off.

`docker-compose.prebuilt.yml` defaults mTLS **off** for transactions-service and fraud-service, because
published images predate the mTLS default (transactions-service has no `mtls` profile, so it could not speak
TLS to an mTLS fraud-service). Turn it on with `MTLS_ENABLED=true MTLS_SPRING_PROFILE=mtls` for images
built from this change or later. Mixing a locally built cards/kyc/frontend with prebuilt old fraud images
needs `MTLS_ENABLED=false`.

**Fraud screening never fails open on a TLS problem.** `FRAUD_FAIL_OPEN=true` (the default) approves when
fraud-service is unreachable. A TLS misconfiguration (for example the `mtls` profile not active, or a bad
certificate) would otherwise silently disable screening, so `FraudServiceClient` treats an UNAVAILABLE whose
cause chain contains an SSL/TLS/handshake failure as fail-closed regardless of the flag and logs it at
ERROR. A plaintext client talking to a TLS server may surface only as a connection reset, which cannot be told
from an outage, so `FraudMtlsProfileTest` also asserts the `mtls` profile binds the fraud channel to the
`fraud-mtls` SSL bundle.

`docker-compose.mtls.yml` no longer exists: its job is now the default.

### Kubernetes

The base manifests keep gRPC plaintext inside the pod network and rely on two layers instead:

1. **NetworkPolicy** ([`kubernetes/base/network-policies/internal-grpc.yaml`](../kubernetes/base/network-policies/internal-grpc.yaml)),
   part of the base. Selecting the fraud, kyc and cards pods with an Ingress policy default-denies everything
   not listed:

   | Pod | Port | Allowed from |
   |---|---|---|
   | `banking-fraud` | 8080 | `banking-transactions`, `banking-cards`; `banking-payments-worker` (added by the payments-shared overlay) |
   | `banking-kyc` | 8091 | `banking-frontend`, `banking-cards` |
   | `banking-cards` | 8092 | `banking-frontend` |
   | all three | metrics (9091, 9092, 9093) | any pod in the `observability` namespace |

   It needs a CNI that enforces NetworkPolicy (Calico, Cilium, recent kindnet). It is L3/L4 only: it limits
   which pods can connect, it does not authenticate them. Kustomize's `labels` transformer adds
   `app.kubernetes.io/*` labels to pod selectors, so callers defined outside the base (the payments worker)
   need their own allow policy in their overlay, as `payments-shared` has.

2. **Mesh mTLS with Linkerd** (the option for the full overlay). `kubernetes/overlays/full` annotates the
   `banking-app` namespace with `linkerd.io/inject: enabled` and opts Jobs out with `linkerd.io/inject: disabled`
   (a sidecar would keep a Job from completing). With Linkerd installed
   (`linkerd install --crds | kubectl apply -f -`, then `linkerd install | kubectl apply -f -`), every pod gets
   a proxy that gives automatic mTLS and workload identity, including gRPC. Without Linkerd the annotation is
   ignored. Optionally add a Linkerd `Server` and `AuthorizationPolicy` per gRPC port to restrict callers by
   ServiceAccount identity, which is the mesh equivalent of `MTLS_ALLOWED_CLIENTS`.
   The base also stamps `sidecar.istio.io/inject: "true"` on every Deployment (an Istio option that predates this
   work). Run one mesh per cluster, not both.

3. **Application mTLS on Kubernetes** through `kubernetes/overlays/mtls`, for clusters without a mesh. It covers
   every internal gRPC hop that Compose does (frontend to kyc and cards, cards to kyc and fraud, transactions to
   fraud, transactions and cards to the accounts ledger) and mounts one Secret per workload (`banking-mtls-<service>` with `ca.crt`, `tls.crt`, `tls.key`),
   created from the per-service directories `dev-ca.sh` writes (commands are in the overlay header). The
   ledger hop keeps its HMAC signature on top of mTLS. Use it instead of Linkerd, not with it. The full-overlay NetworkPolicy
   also admits the Linkerd proxy admin port 4191 from the `linkerd-viz` namespace so dashboards keep working.

## Secrets

Compose and the base manifests carry **dev-only** values (JWT secret, movement secret, database passwords).
Every shared signing or MAC secret must be at least 32 bytes (256 bits); the services refuse to start otherwise.
They stay symmetric on purpose: HMAC-SHA256 with a 256-bit key is not weakened by quantum attacks (see
[post-quantum-cryptography.md](post-quantum-cryptography.md)).
`MOVEMENT_SECRET` and `JWT_SECRET` are separate on purpose: a service that can verify customer tokens must
not be able to sign ledger movements.

`api-gateway` and `user-service` have **no fallback** for `JWT_SECRET`, and `user-service` none for
`DB_PASSWORD` or (with `SEED_SIM_USERS=true`) `SIM_USER_PASSWORD`: each refuses to start when the variable
is unset. Access tokens carry `iss`/`aud` (`JWT_ISSUER`, `JWT_AUDIENCE`), checked by the gateway and
`user-service`. Third-party identity providers are off unless their base URLs are configured, so no
service calls an external host by default. See [authentication.md](authentication.md).

For a real cluster use External Secrets Operator with Vault:

- Component: [`kubernetes/components/external-secrets`](../kubernetes/components/external-secrets)
  (a `SecretStore` for Vault Kubernetes auth plus nine `ExternalSecret`s, and patches that delete the plain
  base Secrets). Ready-made overlay: `kubernetes/overlays/external-secrets` (the full stack plus the component).
- Payments stack: [`external-secrets-payments`](../kubernetes/components/external-secrets-payments) (database,
  MQ, movement, compliance and settlement Secrets) and
  [`external-secrets-payments-sftp`](../kubernetes/components/external-secrets-payments-sftp) (SFTP password,
  pinned host-key fingerprint and host key). Both need the `banking-vault` SecretStore from the core component.
  Ready-made overlay: `kubernetes/overlays/payments-sftp-external-secrets`.
- CI renders both overlays and fails if a workload reads a Secret key that no `ExternalSecret` provides
  (`scripts/check-external-secrets.py`). The only exceptions are the dummy fixtures (`banking-thirdparty-keys`,
  `ai-api-key`, `banking-sim-secret`) and `banking-workflow-credentials`, which the operator provisions
  (kubernetes/README.md).
- It reproduces the exact Secret names and keys the Deployments already reference, so no workload changes:

  | Secret | Key | Vault KV v2 (mount `secret`) |
  |---|---|---|
  | `banking-jwt-secret` | `secret` | `banking/jwt` / `secret` |
  | `banking-movement-secret` | `secret` | `banking/movement` / `secret` |
  | `banking-postgres-secret` | `password` | `banking/postgres` / `password` |
  | `banking-db-credentials` | `user-service-password`, `accounts-service-password`, `transactions-service-password` | `banking/db` |
  | `banking-service-db-credentials` | `kyc-password`, `cards-password`, `openbanking-password` | `banking/db` |
  | `banking-audit-secret` | `hmac-key` | `banking/audit` / `hmac-key` |
  | `banking-openbanking-internal-secret` | `secret` | `banking/openbanking` / `internal-secret` |
  | `banking-openbanking-token-secret` | `secret` | `banking/openbanking` / `token-secret` |
  | `banking-knowledge-secret` | `internal-token` | `banking/knowledge` / `internal-token` |
  | Payments Secrets (`banking-payments-db`, `banking-clearing-db`, `banking-payment-movement`, `banking-payments-worker`, `banking-payments-mq`, `banking-clearing-mq`, `banking-settlement-writer`, `banking-settlement-reader`) | property names = env var names (`dataFrom.extract`) | `banking/payments/<db, clearing-db, movement, worker, mq, clearing-mq, settlement-writer, settlement-reader>` |
  | `banking-payments-sftp` | `SFTP_PASSWORD`, `SFTP_HOST_KEY_SHA256` | `banking/payments-sftp` / `password`, `host-key-sha256` |
  | `banking-payments-sftp-hostkey` | `ssh_host_ed25519_key` | `banking/payments-sftp` / `host-key` |

**Switching from plain Secrets**

1. Install ESO (`helm install external-secrets external-secrets/external-secrets -n external-secrets --create-namespace`)
   and enable Vault's Kubernetes auth. Create a role `banking-app` bound to ServiceAccount `banking-app-sa`
   in namespace `banking-app`, with read on `secret/data/banking/*`.
2. Write the values: `vault kv put secret/banking/jwt secret=...`, `.../movement secret=...`,
   `.../postgres password=...`, `.../db user-service-password=... accounts-service-password=... transactions-service-password=... kyc-password=... cards-password=... openbanking-password=...`,
   `.../audit hmac-key=...`, `.../openbanking internal-secret=... token-secret=...`, `.../knowledge internal-token=...`.
   The kyc, cards and openbanking passwords are embedded in `DATABASE_URL`, so keep them URL-safe. The
   openbanking internal secret must differ from the JWT secret. Changing the audit HMAC key breaks verification
   of events written with the old key (docs/audit-and-approvals.md).
3. Edit `server` and `path` in `secret-store.yaml` for your Vault, then
   `kubectl apply -k kubernetes/overlays/external-secrets`.
4. Check `kubectl -n banking-app get externalsecret` shows `SecretSynced`, then restart the Deployments.
   The existing Secrets are replaced in place (same names); roll the database role passwords with the bootstrap
   job (`banking-service-db-bootstrap-v2`) after changing them in Vault.

Third-party API keys (`banking-thirdparty-keys`) are dummy fixtures and are not part of the component.

## PII and log redaction

**Traces and logs through the OTel Collector** (`config/otel-collector.yaml` for Compose,
`kubernetes/observability/otel-collector.yaml` for Kubernetes; the processor block is identical in both).
Applied before export, in every pipeline (`traces` always, `logs` in Kubernetes):

- `attributes/pii` deletes credential-bearing attributes: `Authorization`, `Cookie`, `Set-Cookie`,
  `X-Api-Key`, `X-Movement-Signature` headers and gRPC authorization metadata, plus `user.email` style attributes.
- `redaction/pii` masks the value of any attribute whose key looks sensitive (`password`, `secret`, `token`,
  `cvv`, `iban`, `account_number`, `card_number`, `email`, `phone`, `db.query.parameter.*`, ...) and scrubs
  emails, card PANs (Visa, Mastercard, Discover, Amex shapes), phone numbers, JWTs and bearer tokens
  from any other attribute value.
- `transform/pii` drops every literal from `db.statement` / `db.query.text` (quoted strings and long digit
  runs), masks `token`/`password`/`api_key` query parameters in URLs, and masks emails, PANs, JWTs and bearer
  tokens inside log bodies.

`python3 scripts/ci/test_otel_redaction.py` (run in CI) loads both configs, checks the blocks are identical,
every pipeline runs them before `batch`, and the regexes mask the samples and leave epoch timestamps, UUIDs
and trace ids alone.

**Application logs.** Java services (transactions-service, accounts-service, api-gateway) register
`com.banking.logging.MaskingMessageConverter` as the `%m`, `%msg` and `%message` words in their
`logback-spring.xml` (and in the shared reference `config/logback-spring.xml`). It masks emails, card numbers
that pass the Luhn check (keeping the last four), JWTs, bearer tokens and `password=`/`secret=`/`token=`/`apiKey` pairs.
The class is copied into each service (there is no shared Java module): keep the three copies identical.
Unit test: `backend/transactions-service/src/test/java/com/banking/logging/MaskingMessageConverterTest.java`,
which also checks that every logback file registers the converter.

Not covered: exception stack traces (messages inside a `Throwable` are not rewritten), Go service logs (they
do not log request bodies or tokens today; add a masking `slog` handler if that changes), and values that never
pass through a logger or span attribute. Do not log request or response bodies.

**OTLP log export limitation.** The converter masks what the Java services write to their own console and file
appenders. If an OTel Java agent or logback OTLP appender ships log records, it reads the raw event message and
bypasses the converter. Those records are only protected by the collector's log pipeline (`transform/pii`
masks emails, card numbers, JWTs and bearer tokens in the body; `redaction/pii` scrubs attributes), which does
**not** mask `password=`/`secret=` style pairs in a log body. The Compose collector now has a logs pipeline with
the same scrubbing in front of a `debug` exporter (counts only); Kubernetes forwards logs to Loki after it.

## PCI scope

`cards-service` **does not store, process or return a primary account number (PAN), CVV, expiry or PIN**, so no
tokenisation vault is added. What it holds:

| Item | Where | Notes |
|---|---|---|
| `token` (UUID) | `cards.cards`, API | opaque reference; the only identifier clients use to authorise |
| `last_four` | `cards.cards`, API | display value only. A random four digits in this demo; with a real issuer it is the real last four |
| `account_id`, `customer_id` | `cards.cards` | ownership, checked against the accounts ledger |
| authorisation record | `cards.authorizations` | card token, idempotency key, amount, merchant, decision |

Because no cardholder data enters the platform, the **PCI scope boundary is the cards-service API edge**:
anything that needs a real PAN (issuing a physical card, a card reveal, authorisation against a scheme) belongs
in a separate, isolated component run by a PCI-compliant processor, which hands this platform only a token and
the last four. The contract in `contracts/proto/cards/` has no PAN/CVV fields, and
`backend/cards-service/internal/service/pci_scope_test.go` fails if a field that looks like cardholder data
(`pan`, `card_number`, `cvv`, `expiry`, `pin`, track data) is added to the proto or the domain structs. That test is the
tripwire for a deliberate scope decision.

If a PAN is ever needed in this repo, the intended design is: a separate schema and database role used only by
a vault module; PAN encrypted with AES-256-GCM (random 96-bit nonce per record, key from a secret injected
through External Secrets, never logged); only the token, last four and BIN stored with the card; the PAN
returned at most once at issuance. Until then, treat that as a design note, not an implemented feature.

Defence in depth for cards data anywhere else on the platform: the log and trace redaction above masks PAN-shaped
values, and fraud-service and transactions-service only handle amounts, merchant categories and ids.

## Verification

| Check | Command |
|---|---|
| Go mTLS (accept, reject off-allowlist, reject plaintext, reject foreign CA) | `cd backend/<fraud\|kyc\|cards>-service && go test ./internal/mtls/` |
| Cards PCI tripwire | `cd backend/cards-service && go test ./internal/service/` |
| Ledger mTLS (allowlist, TLS 1.3, foreign CA, plaintext) | `./gradlew :accounts-service:test --tests '*LedgerMtls*' --tests '*AccountsMtlsProfileTest'` |
| Post-quantum guard | `make check-pqc` (runs `tests/pqc/check-pqc-test.sh` and `scripts/check-pqc.sh`) |
| Certificate script idempotence | `d=$(mktemp -d); sh scripts/certs/dev-ca.sh $d; sh scripts/certs/dev-ca.sh $d` (second run prints no `issued`) |
| Compose renders | `docker compose config` |
| Kubernetes renders | `kubectl kustomize kubernetes/overlays/full`, `.../payments-shared`, `.../external-secrets` |
| OTel scrubbing rules | `python3 scripts/ci/test_otel_redaction.py` |
| Log masking | `./gradlew :transactions-service:test --tests 'com.banking.logging.*'` |

## Known gaps

- The dev CA is a single local CA with long-lived-enough leaves; certificates are read at start, so rotation
  needs a restart. Production needs a real CA or the mesh, short-lived certificates and live reload. The `certs-init`
  base image is tag-pinned, not digest-pinned.
- Per-identity directories keep services from reading each other's keys, but Docker's `subpath` volume mount
  needs a recent Docker Engine and Compose (v2.27+ / Engine 26+).
- NetworkPolicy covers ingress to fraud, kyc, cards, accounts and notification only; there is no default-deny egress and no policy for the
  other services.
- Vault is a placeholder `SecretStore`; the ExternalSecret component was rendered with kustomize but not applied
  against a live ESO and Vault.
- Collector processors are covered by a regex-semantics test (`scripts/ci/test_otel_redaction.py`, Python `re`),
  not by `otelcol-contrib validate` or a running collector.
