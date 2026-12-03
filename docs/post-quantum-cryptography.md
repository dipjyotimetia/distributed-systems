# Post-quantum cryptography plan

Status: **Phases 0 to 2 implemented, Phases 3 and 4 partly** (see the checkboxes). This document lists where
post-quantum cryptography (PQC) applies in this repository, where it does not, and what has been adopted. It builds on
[security-architecture.md](security-architecture.md), which describes the controls as they are today.

## Threat model in one paragraph

A large quantum computer breaks the public-key algorithms (RSA, ECDH/X25519, ECDSA, Ed25519) through Shor's
algorithm. It does not break symmetric cryptography or hashes in practice: Grover's algorithm at most halves the
effective strength, so HMAC-SHA256 with a 256-bit key and AES-256 stay sound. Two risks follow:

1. **Harvest now, decrypt later (HNDL)**: someone records TLS or SSH traffic today and decrypts it once a quantum
   computer exists. This affects **key exchange**, and it matters *now* for long-lived data such as KYC documents,
   PII, card and account data, and ISO 20022 statements.
2. **Forged signatures**: a future attacker forges certificates or signed tokens. This affects **signatures**, but
   only once a quantum computer exists, because an old signature cannot be forged retroactively to hijack a past
   session. This is less urgent and the ecosystem is less mature (ML-DSA certificates are not yet accepted by
   browsers or most TLS stacks).

So the priority is: **hybrid key exchange on every TLS and SSH hop first, then signatures and PKI, with crypto
agility throughout.** Hybrid means classical + PQ together (`X25519MLKEM768` for TLS, `mlkem768x25519-sha256`
for SSH), so a flaw in the newer algorithm does not weaken today's security. Standards: FIPS 203 (ML-KEM),
FIPS 204 (ML-DSA), FIPS 205 (SLH-DSA).

## Inventory

### Where PQC applies (asymmetric crypto)

| # | Surface | Today | Exposure | PQC action |
|---|---|---|---|---|
| A1 | Edge TLS: browser to ingress (Kubernetes production) | Not configured in repo (Phase 10 open item) | **HNDL, highest**: carries customer PII and session cookies | Use an ingress (NGINX/Envoy built on OpenSSL 3.5+ or BoringSSL) with `X25519MLKEM768` first in the group list, classical groups as fallback |
| A2 | Internal gRPC mTLS, Go servers: fraud, kyc, cards (`backend/*/internal/mtls/mtls.go`) | **Done**: TLS 1.3 minimum, Go default groups (hybrid first), `MTLS_PQ_REQUIRED=true` in Compose | HNDL | Handshake tests assert `X25519MLKEM768` |
| A3 | Frontend (Node 26) to kyc and cards (`frontend/src/lib/grpc/mtls.ts`) | **Done**: TLS 1.3, `ecdhCurve` hybrid first when the runtime supports it, hybrid only with `MTLS_PQ_REQUIRED` | HNDL: KYC and card data | Jest handshake test |
| A4 | Java gRPC clients: transactions to fraud (Spring SSL bundle `fraud-mtls`), payments-worker to fraud and ledger (`FraudChannel`, `grpc-netty-shaded`) | **Done, no code change**: JDK 25.0.5 (the pinned runtime image and CI's Temurin 25) lists `X25519MLKEM768` first in its default JSSE named groups | HNDL | `FraudChannelPqNegotiationTest` in transactions and payments fails if a JDK ever drops it. The plan's earlier assumption that JDK 25 lacked hybrid TLS was wrong for current 25 updates |
| A5 | Ledger hop: transactions, cards and payments-worker to accounts `:9092` | **Done**: mTLS, TLS 1.3, client allowlist, HMAC signature kept | HNDL of movement data on the wire | `LedgerMtlsTest`, `AccountsMtlsProfileTest`, `LedgerMtlsProfileTest` |
| A6 | Mesh mTLS (Linkerd option, `kubernetes/overlays/full`) and the `kubernetes/overlays/mtls` app-level option | Linkerd defaults / dev-CA leaf certs | HNDL | Use a Linkerd release whose proxy offers ML-KEM hybrid key exchange (check the release notes for the version you install); the app-level overlay inherits A2 to A4 |
| A7 | Data-store connections: Postgres, Redpanda/Kafka, Temporal, MongoDB, Redis, RustFS (S3) | Plaintext in Compose (`sslmode=disable`) | HNDL in production, where these hops cross nodes | When production overlays turn TLS on, set hybrid groups (PostgreSQL 18 `ssl_groups`, OpenSSL 3.5-based client libraries). Not worth doing in Compose |
| A8 | SFTP file exchange (payments, Apache MINA SSHD 2.20.1 client; `atmoz/sftp` server; Ed25519 host key) | **Done**: `mlkem768x25519-sha256`, then `sntrup761x25519`, then classical; `SFTP_KEX_ALGORITHMS` override; negotiated KEX logged | **HNDL: ISO 20022 statements are long-lived financial records** | MINA's PQ KEX needs Bouncy Castle (`bcprov`) on the classpath, now added. `SftpKexTest` negotiates against an in-process server |
| A9 | Outbound HTTPS from Python services (LiteLLM providers in ai-service, any vendor API) and from Java services | OpenSSL of the base image / JDK | HNDL of prompts that may hold customer data | Python 3.15 images link OpenSSL 3.5+, so hybrid is offered automatically when the provider supports it. Nothing to build; record it in the inventory |
| A10 | Open banking recipients (`openbanking-service`): mTLS certificate binding (RFC 8705 `x5t#S256`) | Recipient's own certificate, TLS terminated in front | HNDL at the recipient ingress; thumbprint is SHA-256 (fine) | Covered by A1 for the separate recipient ingress. If FAPI `private_key_jwt` is ever added, keep the JWS `alg` an allowlist so ML-DSA can be added later (C3) |
| A11 | Dev CA (`scripts/certs/dev-ca.sh`) | **Done**: ECDSA P-256 by default (`DEV_CA_KEY_ALG`) | Signatures | See Phase 3 |

### Where PQC does not apply (symmetric crypto, keep as is)

These are already quantum-resistant at their key sizes. **No algorithm change**; only the hygiene in Phase 2.

| Control | Algorithm | Where |
|---|---|---|
| Customer JWTs (user-service issues, gateway and services verify) | HS256, `kid` + previous key | `JwtTokenService.cs`, `JwtUtil.java`, `JwtTokenUtil.java`, Go `auth` packages, `knowledge-service/auth.py` |
| Ledger movement signatures | HMAC-SHA256 over `MOVEMENT_SECRET` | `LedgerGrpcService.java`, `cards-service/internal/ledger` |
| Agent mandates and step-up tokens | HMAC-SHA256 subkey of `MOVEMENT_SECRET` | `MandateSigner.java` |
| Audit hash chain | HMAC-SHA256, `hash_alg` column (`hmac-sha256-v1`) | kyc and disputes `internal/audit` |
| Open banking internal and recipient tokens | HS256 | `openbanking-service/internal/auth` |
| AI reviewer token, internal tokens | HS256 / shared secret | `reviewer_token.py`, `AiReviewerInternalTokens.java` |
| Password and client-secret hashing | Memory/CPU-hard hashes | user-service, openbanking `HashSecret` |
| Certificate and host-key pinning | SHA-256 thumbprints | open banking `x5t#S256`, `SFTP_HOST_KEY_SHA256` |
| At-rest encryption (volumes, S3, backups) | AES-256 (provider) | Infra; only the KMS key-wrapping layer may later move to ML-KEM, by the vendor |

The design choice to keep internal tokens symmetric is a PQC advantage: there is no RSA/ECDSA JWT signing key to
migrate. Do not move internal tokens to asymmetric JWS just for PQC.

## Phased plan

Each phase is independently mergeable. Java changes bump `serviceVersion` in the service's `gradle.properties`.

### Phase 0: prove the current state (small, do first)

Goal: know which hops are already hybrid instead of assuming it.

- [x] Go: in each `internal/mtls/mtls_test.go` (fraud, kyc, cards; keep the three copies identical), add a
      handshake test over `net.Pipe`/loopback that asserts `ConnectionState().CurveID == tls.X25519MLKEM768`.
      This catches a future `CurvePreferences` change or a Go downgrade.
- [x] Node: a Jest test in the frontend that opens a TLS connection with the same options as
      `src/lib/grpc/banking.ts` against a local `tls.createServer` and checks the negotiated group
      (`tlsSocket.getEphemeralKeyInfo()` / OpenSSL group name).
- [x] Java: a test next to `FraudMtlsProfileTest` that records the negotiated named group, documenting that it
      is classical today (expected to flip in Phase 1).
- [x] SFTP: a unit test on `SftpFileExchange`'s `SshClient` that lists the configured KEX factories.
- [x] This document's inventory is the single source; `docs/security-architecture.md` links to it.

### Phase 1: hybrid key exchange on every encrypted hop (HNDL)

- [x] **Go mTLS** (A2): set `MinVersion: tls.VersionTLS13` in `serverConfig` and `clientConfig`. Leave
      `CurvePreferences` nil so the Go defaults (hybrid first) apply. Add opt-in `MTLS_PQ_REQUIRED=true` that
      sets `CurvePreferences: []tls.CurveID{tls.X25519MLKEM768}` so a non-PQ peer is refused; off by default
      until A4 is done, otherwise Java callers break.
- [x] **Node** (A3): if Phase 0 shows hybrid is not negotiated, set `ecdhCurve: 'X25519MLKEM768:X25519:P-256'`
      and `minVersion: 'TLSv1.3'` in the gRPC credentials.
- [x] **Java** (A4), pick one:
  1. *Preferred*: move the toolchain to a JDK whose JSSE ships hybrid TLS 1.3 key exchange (JEP 527,
     `X25519MLKEM768`), then set `jdk.tls.namedGroups` if it is not on by default. Check which JDK release
     delivers it before scheduling; this follows `docs/dependency-upgrade.md`.
  2. *Earlier*: Bouncy Castle JSSE (`bctls`) as the SSL provider for the two fraud channels only. Adds a
     dependency and a provider-ordering test; only worth it if HNDL on fraud-screening traffic is judged material
     (it carries amounts and account ids).
  3. *Accept*: document the two hops as classical until option 1 lands. Fraud traffic is short-lived screening
     data; this is the cheapest option.

  Outcome: none needed. JDK 25.0.5 negotiates `X25519MLKEM768` by default, so no Bouncy Castle TLS provider was
  added; `FraudChannelPqNegotiationTest` guards it. `MTLS_PQ_REQUIRED=true` is now the Compose default for the Go
  servers and the frontend (the Kubernetes `mtls` overlay leaves it off).
- [x] **Ledger hop** (A5): when the open Phase 10 item adds mTLS to accounts `:9092`, issue an `accounts-service`
      leaf from `dev-ca.sh`, add it to the mTLS overlay, and inherit the Java/Go settings above. Keep the HMAC
      movement signature: transport and message integrity stay separate controls.
- [x] **SFTP** (A8): set the client KEX order explicitly in `SftpFileExchange` (hybrid first, classical last),
      with a setting such as `SFTP_KEX_ALGORITHMS` so an external bank SFTP server that lacks PQ KEX still works.
      Log the negotiated KEX at INFO for each session so operators can see which counterparties are classical.
      Upgrade `sshd-sftp` if 2.20.1 lacks the ML-KEM factory.
- [ ] **Edge and mesh** (A1, A6): when the production ingress lands (Phase 10), choose an ingress build with
      OpenSSL 3.5+/BoringSSL and list `X25519MLKEM768` first. Pin the Linkerd version that supports ML-KEM in
      `kubernetes/overlays/full` docs.
- [ ] **Data stores** (A7): in production overlays that enable TLS to Postgres/Kafka/Temporal, set hybrid groups
      on the server side. Out of scope for Compose.

Acceptance: every Phase 0 test asserts a hybrid group, and `MTLS_PQ_REQUIRED=true` is the Compose default.

### Phase 2: symmetric key hygiene

Symmetric algorithms stay. Make sure every key is 256-bit so the Grover margin is clear, and fix the startup
checks that are missing.

- [x] Enforce at least 32 bytes for `MOVEMENT_SECRET` and the `movement.exact-*-secret` keys
      (`LedgerGrpcService` only checks non-blank; cards-service only checks non-empty; transactions'
      `MandateSigner` likewise). The gateway, user-service, disputes and the audit logs already enforce 32 bytes.
- [x] Same 32-byte floor for `OPENBANKING_TOKEN_SECRET`, the open banking internal secret, and the
      knowledge-service internal token (whose comparison should also become `hmac.compare_digest`).
- [x] Document the 32-byte rule in `docs/security-architecture.md` (Secrets section) and in the Vault write
      commands.

### Phase 3: signatures and PKI (prepare, do not rush)

Signatures are not an HNDL risk, and ML-DSA in X.509/TLS is not broadly supported yet. Keep this phase to agility
and an experiment.

- [x] **Dev CA**: parameterise the key algorithm in `dev-ca.sh` (`DEV_CA_KEY_ALG`, default `ec:P-256`, which is
      smaller and faster than RSA-2048 and is the more likely partner in future composite certificates). Keep
      `rsa:2048` available. All three runtimes already accept ECDSA leaves.
- [x] **ML-DSA spike** (`make pqc-mldsa-spike`, `scripts/certs/mldsa-spike.sh`; not used by defaults). Result
      (OpenSSL 3.5.10, 2026-12-03): an ML-DSA-65 CA and leaves verify, and OpenSSL completes a mutual TLS 1.3
      handshake with `mldsa65` signatures and group `X25519MLKEM768`. Go, JVM and Node were not tried yet.
      Original scope: with OpenSSL 3.5+ in the `certs-init` image, issue an
      `ML-DSA-65` CA and leaves into a separate directory and record which runtimes complete an mTLS handshake
      (Go, Node, Java, Linkerd). Write the result as a dated note in this document. Revisit when the composite
      ML-DSA certificate drafts are finalised and runtimes support them.
- [ ] **Production CA**: when the Phase 10 production CA and short-lived certificates are chosen (cert-manager,
      Vault PKI or a mesh CA), require that it can issue ML-DSA or composite certificates on its roadmap, and keep
      leaf lifetimes short so an algorithm switch is a rotation, not a migration.
- [ ] **SFTP host key**: keep Ed25519; move to a PQ host-key algorithm once OpenSSH and MINA SSHD both ship one.

### Phase 4: crypto agility and governance

- [x] Keep algorithm identifiers in data where signatures or MACs are stored. The audit log already does this
      (`hash_alg`); follow the same pattern for any new signed artefact, for example `alg` in mandate tokens if
      they ever become asymmetric.
- [ ] For any future asymmetric signing feature (non-repudiable audit export, signed ISO 20022 files, FAPI
      `private_key_jwt`, signed statements), design with an algorithm allowlist that can add ML-DSA, and prefer
      ML-DSA or hybrid from the start where the counterparty supports it.
- [x] (`scripts/check-pqc.sh`, `make check-pqc`, CI step "Post-quantum crypto guard") Add a CI check, as `scripts/check-*.sh`, that fails on new uses of RSA key generation below 3072 bits,
      `MinVersion` below TLS 1.3 in internal mTLS code, or `CurvePreferences` lists without a hybrid group.
- [x] Review this document at each JDK, Go, Node and OpenSSL upgrade (`docs/dependency-upgrade.md` now says so).

## Order and effort

| Phase | Effort | Value | Depends on |
|---|---|---|---|
| 0: prove current state | Small (tests only) | High: turns assumptions into checks | none |
| 1: hybrid key exchange | Small for Go/Node/SFTP; Java depends on the option chosen | **Highest (HNDL)** | 0; ledger and edge parts ride on open Phase 10 items |
| 2: symmetric hygiene | Small | Medium | none |
| 3: signatures and PKI | Medium, mostly research | Low today, rising | ecosystem support |
| 4: agility and governance | Small, ongoing | Medium | none |

Suggested first PR: Phase 0 tests plus the Go `MinVersion` change and Phase 2 key-length checks.

## Non-goals

- Replacing HMAC-SHA256 or HS256: they are not threatened.
- PQ-only (non-hybrid) key exchange: hybrid is the current recommendation and keeps interoperability.
- PQC inside Compose data-store connections, which are plaintext on a single host.
