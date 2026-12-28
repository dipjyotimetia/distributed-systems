# Full-stack dependency upgrade

> Historical engineering record. See the [current project guide](../README.md) for supported workflows.

The upgrade starts from `dipjyotimetia/distributed-systems` `main` at `82bd0f6`. Version checks used official package registries, image registries, and maintainer releases. The application uses Java 25 LTS, Go 1.27.5, .NET 10 LTS, Python 3.15.3, and Node.js 26.15.1. A follow-up pass on 2026-11-22 moved Spring Boot to `4.2.0` / Spring Cloud to `2026.0.0`, Flyway to `12.11.0` (Boot-managed line), OpenAPI Generator to `7.27.0`, Avro to `1.12.2`, AWS SDK to `2.59.7`, NuGet `Newtonsoft.Json`/`Npgsql` patches, Python `watchfiles` to `1.3.0`, and refreshed Go module graphs with `go get -u`.

Redpanda is the Kafka-compatible broker for Compose, Kubernetes, and the integration stack. The Kubernetes DNS name remains `banking-kafka:9092`, with Schema Registry on `banking-kafka:8081`. Event topics default to Confluent Avro (`KAFKA_VALUE_FORMAT=avro`); schemas live under `contracts/avro/`. Avro `1.12.2` requires trusting generated SpecificRecord packages (`org.apache.avro.SERIALIZABLE_PACKAGES` / `ClassSecurityValidator`); both Java producers call this for `com.banking.events` at encoder startup. Producers publish through transactional outboxes (claim, broker ack, then `published_at`; transactions-service also quarantines poison rows). The notification service uses franz-go (plus `twmb/avro` and `franz-go/pkg/sr` for Avro) and commits only after processing a record. MongoDB deduplicates replays using the existing transaction/status unique index. The SASL overlay still accepts PLAIN clients and provisions their bootstrap account through secret references.

Automated version PRs are driven by [`renovate.json`](../renovate.json), which extends the shared [repo-index preset](https://github.com/dipjyotimetia/repo-index/blob/main/default.json): weekly (Monday, Australia/Melbourne), grouped by ecosystem, with holds for the majors below. Prefer reviewing Renovate groups over one-off manual bumps unless a security alert needs an immediate patch.

Renovate does not stop at the first Gradle repository that answers, as Gradle does: it queries every one. `renovate.json` therefore sets the lookup registries itself. Java libraries use Google's Maven Central mirror only, because Maven Central rate-limits Renovate's shared IPs (HTTP 429). Gradle plugins also use the plugin portal, which has the markers the mirror lacks. NuGet lookups merge the v3 and v2 feeds, so one failed v3 request no longer leaves a package without a result.

## Versions held below latest

Checked on 2026-12-22.

| Dependency | Installed | Latest checked | Blocker and upgrade step |
| --- | --- | --- | --- |
| Frontend TypeScript | 6.0.3 | 7.1.2 | typescript-eslint 8.77.0 and eslint-config-next 16.5.3 declare TypeScript below 6.1. Upgrade when their parser supports TypeScript 7. |
| Frontend ESLint | 9.39.5 | 10.17.0 | The Next.js preset includes import, React, and JSX accessibility plugins whose peer ranges stop at 9. Upgrade when the preset ships compatible plugin versions. |
| ASP.NET Core JWT bearer provider | 10.0.16 | 11.0.1 | The 11 release targets .NET 11. Upgrade with the service's next eligible .NET LTS runtime. |
| Npgsql EF Core provider | 10.0.4 | 11.0.0 | The 11 line targets .NET 11. Stay on the 10.x line with `net10.0`. |
| Flyway | 12.11.0 | 13.15.0 | Spring Boot 4.2 manages Flyway 12.11. Stay on the Boot-managed major until Boot moves. |

Cleared in the 2026-12-22 pass:

- **Frontend OpenTelemetry** moved to API 1.10, SDK 3.2.0 and the 0.303.0 exporter and instrumentations. They have to move together: SDK 2.x requires an API below 1.10, and the 0.303 exporter requires 1.10.
- **Artemis** moved to broker 2.57.0, matching the client. The image is now published as `apache/artemis`; `apache/activemq-artemis` stops at 2.44.0. A broker instance stores the install path of the image that created it, and that path changed, so 2.57.0 cannot start on an instance from the old image. Compose uses a new volume and the `payments-local` overlay a new directory on its volume claim. Messages still queued in the old development broker are not carried over: let the queues drain before upgrading.
- **ClickHouse** moved to 26.12 in Compose and Kubernetes. A volume created by 25.8 or 26.9 with the repository's init SQL opened in 26.12 with all 14 tables and views.
- **Contract tools** moved to buf 1.76.0, protoc 37.1, grpcio-tools 1.86.1, avrogen 2.31.0, oasdiff 1.46.0 and OpenAPI Generator CLI 7.28.0, and the generated code was regenerated.

Renovate does not update the versions pinned in `scripts/`, workflow toolchains and runner images, `.github/workflows/workflow-proto.yml`, the `tests/` container stacks, `kubernetes/` or `scripts/ci/check-docker-image-tags.py`. Check those by hand.

`simulation-client` was Node.js only at the time of this audit; it is a Go module now. Production npm audits were clear. The Python, NuGet, and final Maven audits reported no known findings. Go scans reported no reachable findings in the services or Temporal harness. Full frontend and simulation audits still report moderate findings in development dependencies, mainly Jest's glob/minimatch chain. Update the test toolchain when it resolves patched releases within supported dependency ranges.

## Stateful upgrade evidence

- PostgreSQL 15 to 18.7 used a logical backup and restore into a fresh database. Account balances matched the movement ledger after restart. The existing volume and PVC mount paths still point at their configured data directories. An existing PostgreSQL 15 data directory requires migration before PostgreSQL 18 can start.
- MongoDB 7.0 to 8.0.38 to 9.0.8 used a separate volume and advanced feature compatibility at each step. The notification document and unique index survived each upgrade and the final restart.
- Redis 7 to 8.10.3 loaded a copied RDB from an isolated instance. The rate-limit hash and expiry survived restart.
- Grafana 10 to 13.3.1 reopened an isolated SQLite volume initialized with the repository provisioning and reported a healthy database after restart.
- Loki's Kubernetes storage is pod-local. The updated configuration uses TSDB schema v13 and receives logs over native OTLP. A synthetic log sent through the updated Collector was queryable in Loki. An OTLP trace ingested by Jaeger 2.23 was queryable through both its v3 API and the legacy trace-by-ID endpoint.

These rehearsals used synthetic data. Schedule any live data migration separately and retain the original data for recovery. The Kafka-to-Redpanda change replaces the Kubernetes broker's pod-local store. Environments that retain Kafka data or consumer offsets elsewhere need a separately planned migration.

## Baseline and verification

The original frontend had 166 passing unit tests. Its coverage command already failed the 30% line, statement, and branch gates. After the upgrade, all 166 tests pass and the three coverage measures improve, but remain below those gates and the repository's 80% target. Several Go packages also started below 80%. Coverage thresholds were kept in place.

The original transactions-service Maven build failed to run its Protobuf compiler on macOS ARM. Its replacement builds with the platform-specific compiler and gRPC plugin. The final Java suites ran 85 tests, including the PostgreSQL-backed accounts tests.

The Go suites, legacy Temporal history replay, Python service tests, frontend lint and type checks, Buf build/lint/breaking checks, binding regeneration, and Compose and Kustomize rendering passed locally. The banking journeys exercised identity, ledger integrity, transfer worker replacement, consumer and broker recovery, synchronous statements, disputed transfers, and asynchronous statement generation and expiry. The Kubernetes resources were rendered locally.

## Post-quantum checks on runtime upgrades

When the JDK, Go, Node or OpenSSL (base image) version changes, run `make check-pqc` and the negotiation tests
listed in [post-quantum-cryptography.md](post-quantum-cryptography.md) (Go `internal/mtls`, frontend
`src/lib/grpc`, `FraudChannelPqNegotiationTest`, `SftpKexTest`). They fail if the new runtime stops offering
hybrid ML-KEM key exchange. Update the inventory in that document if a runtime adds new PQ support.
