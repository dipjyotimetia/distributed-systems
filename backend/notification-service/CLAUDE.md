# notification-service (Go, Kafka → MongoDB → providers)

- Layout: `cmd/server`, `internal/consumer` (franz-go; decode → store/deliver → commit; Avro via Schema Registry with JSON fallback), `internal/store` (MongoDB, delivery leases, `maxAttempts=8`), `internal/notify` (SendGrid/Twilio/Slack), `internal/api` (HTTP), `internal/events`.
- Test: `go test ./...`. Replay gate: `make replay-gate SERVICE=notification-service` (runs in CI, needs Docker).
- Storage is **MongoDB**, not Postgres (`MONGO_URI`, db `notifications`).
- Generated (don't hand-edit):
  - `internal/events/events_gen.go` comes from `bash scripts/avro-gen.sh`.
  - `internal/api/openapi.gen.go` comes from oapi-codegen over `contracts/openapi/notifications.yaml` **plus a `Handler*` → `OpenAPIHandler*` rename** (see `scripts/check-contract-drift.sh`). A plain regen won't match.
- Records that fail to decode are quarantined, then committed. Deliveries resume even when Kafka is down.
- Only `/api/v1/notifications/me` checks the JWT in-service.
