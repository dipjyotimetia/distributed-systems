# fraud-service (Go, gRPC `FraudChecker`)

- Layout: `cmd/server` (gRPC `GRPC_PORT` 8080 with `grpc.health.v1` and graceful stop on SIGTERM, `/metrics` on 9091), `internal/fraud` (`checker.go` rules, `external.go` optional Sift/MaxMind), `gen/fraud/v1` (generated).
- **Vendor integrations are optional and opt-in.** Sift needs `SIFT_API_KEY` + `SIFT_EVENTS_URL`; MaxMind needs `MAXMIND_ACCOUNT_ID` + `MAXMIND_LICENSE_KEY` + `MAXMIND_SCORE_URL`. There are no placeholder keys or default endpoints; with nothing configured requests are scored on the rules alone. Responses are parsed (Sift `payment_abuse` score, minFraud `risk_score`/100); an unparseable answer counts as a failure, and a score ≥0.9 declines (`external-high-risk:<vendor>`). Stripe Radar is not called: a check must never change vendor state (the old value-list POST added users to a block list).
- Test: `go test ./...` (no env needed). There is no lint step in CI; gofmt runs via the Claude hook.
- `gen/` comes from `contracts/proto/fraud/fraud.proto`. It is regenerated and verified by the "Verify fraud gRPC bindings" step in `.github/workflows/workflow-proto.yml`, *not* by `check-contract-drift.sh`. cards-service imports this `gen/` via a `replace` directive, so changes here affect cards.
- **Fail-open is not decided here.** transactions-service treats errors as approve unless `FRAUD_FAIL_OPEN=false`. cards-service treats errors as decline (fail-closed).
- Vendors are only called for `highRiskMCCs`. If all *configured* vendors fail, a rule-approved request with score >0.3 is declined (`external-verification-unavailable`). Unconfigured vendors never decline.
- Transaction types: only `WITHDRAWAL` has its own rule; anything else (e.g. cards' `CARD_PURCHASE`) uses the default rules.
- Deliberate quirks, do not "fix": the 7ms sleep in `evaluate`, and keepalive `MaxConnectionAge` = 1m (connection observability).
- `internal/mtls/mtls.go` must stay identical to the kyc and cards copies.
