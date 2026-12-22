# simulation-client (Go: traffic, stack checks, HTTP and Kafka record and replay)

- Layout: `cmd/simulation-client` (subcommands), `internal/journey` (what customers and staff do), `internal/client` (every API operation, sessions, `Var`), `internal/events` (Kafka and Schema Registry), `internal/recording` (file format), `internal/replay` (HTTP replay), `internal/traffic` (continuous mode).
- Test: `go vet ./... && go test -race ./...`. No services needed; the event tests use an in-process Kafka.
- `internal/journey/contract_test.go` reads `../contracts` and the frontend and user-service routes. It fails when an operation, RPC or topic has no journey: add it to `internal/client/operations.go` and call it, or explain it in `internal/journey/coverage.go`.
- Pass ids and generated values between steps as `Var` (`response.Ref("id")`, `client.UUID()`, `Sprintf`), not as plain strings. A `Var` is what lets a replay put in the new value; a plain string is replayed as it was.
- Secrets go through `t.Credential(...)`, so a recording holds the setting's name and not its value.
- Kafka records are published without compression, because the Python consumer has no snappy.
- `replay kafka` has no default broker on purpose. Keep it that way.
- `package.json` only carries the version that the release job syncs. Never edit it.
