# notification-service (Go, Kafka → MongoDB → providers)

- Layout: `cmd/server`, `internal/consumer` (franz-go; decode → store/deliver → commit; Avro via Schema Registry with JSON fallback), `internal/store` (MongoDB, delivery leases, `maxAttempts=8`), `internal/notify` (SendGrid/Twilio/Slack), `internal/api` (HTTP), `internal/events`.
- Test: `go test ./...`. Replay gate: `make replay-gate SERVICE=notification-service` (runs in CI, needs Docker).
- Storage is **MongoDB**, not Postgres (`MONGO_URI`, db `notifications`).
- Generated (don't hand-edit):
  - `internal/events/events_gen.go` comes from `bash scripts/avro-gen.sh`.
  - `internal/api/openapi.gen.go` comes from oapi-codegen over `contracts/openapi/notifications.yaml` **plus a `Handler*` → `OpenAPIHandler*` rename** (see `scripts/check-contract-drift.sh`). A plain regen won't match.
- Records that fail to parse/validate are quarantined, then committed. Schema Registry failures (transport, timeout, 5xx/408/429) are `RetryableError`: retried in place with backoff (5 attempts), then `Run` returns without committing and `main` reconnects with backoff (1s..30s). Only a registry 4xx (e.g. unknown schema id) quarantines. Deliveries resume even when Kafka is down.
- Every read route checks the JWT in-service (`JWT_SECRET` ≥32 bytes, required at startup; HS256, `exp`, numeric `userId`). `/api/v1/notifications` and `/me` return the caller's own notifications; `/{user_id}` needs the caller to be that user or have `ADMIN` in the comma-separated `roles` claim (403 otherwise). Read receipts live in `{collection}_reads` and cover the latest 1000 notifications. `POST /api/v1/notifications/me/read` marks those ids, or the whole window when `ids` is omitted. An unknown id is a 404 and writes nothing. Repeating a receipt keeps the first `readAt`. Each notification includes `deliveries` (`email`, `sms`, `slack`) with `state` (`PENDING`, `DELIVERED`, `EXHAUSTED`) and `attempts`. The lease and due time stay in Mongo.
