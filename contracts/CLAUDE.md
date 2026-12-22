# contracts/ (source of truth)

Generated code is checked in. `.github/workflows/workflow-proto.yml` (job `verify`) regenerates it and diffs, and on PRs also runs `buf breaking` and `oasdiff breaking`. After any contract change, regenerate and commit the output in the same PR.

A breaking OpenAPI change that is intended (for example a new value in a response enum) is accepted only by a line in `contracts/openapi/breaking-exceptions/<spec>.txt` that holds the change's operation, path and exact oasdiff message, with a reason comment. Each line accepts that one change; anything else still fails. Remove the lines once the change is on main.

| Changed | Regenerate with | Output |
|---|---|---|
| `proto/kyc`, `proto/cards` (frontend use) | `bash scripts/frontend-proto.sh` | `frontend/src/gen/{kyc,cards}` |
| `proto/workflows/` (separate buf module) | `bash scripts/workflow-proto.sh` | `backend/disputes-service/internal/generated`, accounts `statements/generated` |
| other `proto/*` (Go/Python gRPC) | No in-place script. `bash scripts/check-contract-drift.sh` regenerates into a temp dir and diffs; run its protoc commands with the repo as output. Fraud is verified in `workflow-proto.yml` instead | each service's `gen/` |
| `avro/*.avsc` | `bash scripts/avro-gen.sh` (Go: notification `internal/events/events_gen.go`). Java Avro is built at compile time | also copy to `backend/ai-service/temporal/avro/` byte-for-byte |
| `openapi/{transactions,accounts,payments,disputes}.yaml` | `bash scripts/generate-openapi-financial-clients.sh` | `frontend/src/gen/openapi/*` |
| `openapi/*` used by Temporal tests | `make generate-openapi-temporal` | `tests/integration/temporal/openapi` |
| `openapi/transactions.yaml` | also run `scripts/check-movement-contract.py` | — |
| `openapi/{transactions,accounts,disputes}.yaml` (ai-service clients) | `bash scripts/generate-openapi-ai-clients.sh` | `backend/ai-service/{transactions,accounts,disputes}_client`, `ai_contract` |
| `openapi/users.yaml` | no generator: update `backend/user-service/Generated/` by hand | — |

- Tool versions are pinned and the scripts assert them: buf 1.76.0, protoc 37.1, protoc-gen-go 1.36.12, protoc-gen-go-grpc 1.6.2, oapi-codegen 2.9.0.
- Kafka payloads are Avro (Confluent wire format), not protobuf. `avro/README.md` has the topic/producer/consumer table.
- Avro changes must stay BACKWARD compatible: CI runs `scripts/check-avro-compat.py` against the PR base, and `scripts/schema-registry-compat.sh` sets BACKWARD on the registry subjects.
- Prefer additive, backward-compatible changes. Breaking checks run against the PR base.
