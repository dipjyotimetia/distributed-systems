# notification-service (Go, Kafka → MongoDB → providers)

- Layout: `cmd/server`, `internal/consumer` (franz-go; decode → store/deliver → commit; Avro via Schema Registry with JSON fallback), `internal/store` (MongoDB, delivery leases, `maxAttempts=8`), `internal/notify` (SendGrid/Twilio/Slack), `internal/api` (HTTP), `internal/events`.
- Email, SMS and Slack are opt-in. A channel is skipped (not retried, and not called) unless its credentials and destination are set: `SENDGRID_API_KEY` + `SENDGRID_FROM` + `SENDGRID_TO`, `TWILIO_ACCOUNT_SID` + `TWILIO_AUTH_TOKEN` + `TWILIO_FROM` + `TWILIO_TO`, or `SLACK_WEBHOOK_URL`. There are no placeholder keys or default recipient addresses.
- Test: `go test ./...`. Replay gate: `make replay-gate SERVICE=notification-service` (runs in CI, needs Docker).
- Storage is **MongoDB**, not Postgres (`MONGO_URI`, db `notifications`).
- Generated (don't hand-edit):
  - `internal/events/events_gen.go` comes from `bash scripts/avro-gen.sh`.
  - `internal/api/openapi.gen.go` comes from oapi-codegen over `contracts/openapi/notifications.yaml` **plus a `Handler*` → `OpenAPIHandler*` rename** (see `scripts/check-contract-drift.sh`). A plain regen won't match.
- Records that fail to parse/validate are quarantined, then committed. Schema Registry failures (transport, timeout, 5xx/408/429) are `RetryableError`: retried in place with backoff (5 attempts), then `Run` returns without committing and `main` reconnects with backoff (1s..30s). Only a registry 4xx (e.g. unknown schema id) quarantines. Deliveries resume even when Kafka is down.
- Every read route checks the JWT in-service (`JWT_SECRET` ≥32 bytes, required at startup; HS256, `exp`, numeric `userId`). `/api/v1/notifications` and `/me` return the caller's own notifications; `/{user_id}` needs the caller to be that user or have `ADMIN` in the comma-separated `roles` claim (403 otherwise).
