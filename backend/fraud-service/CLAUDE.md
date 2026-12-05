# fraud-service (Go, gRPC `FraudChecker`)

- Layout: `cmd/server` (gRPC `GRPC_PORT` 8080, `/metrics` on 9091), `internal/fraud` (`checker.go` rules, `external.go` Stripe Radar/Sift/MaxMind), `gen/fraud/v1` (generated).
- Test: `go test ./...` (no env needed). There is no lint step in CI; gofmt runs via the Claude hook.
- `gen/` comes from `contracts/proto/fraud/fraud.proto`. It is regenerated and verified by the "Verify fraud gRPC bindings" step in `.github/workflows/workflow-proto.yml`, *not* by `check-contract-drift.sh`. cards-service imports this `gen/` via a `replace` directive, so changes here affect cards.
- **Fail-open is not decided here.** transactions-service treats errors as approve unless `FRAUD_FAIL_OPEN=false`. cards-service treats errors as decline (fail-closed).
- Vendors are only called for `highRiskMCCs`. If all vendors fail, a rule-approved request with score >0.3 is declined (`external-verification-unavailable`).
- Deliberate quirks, do not "fix": the 7ms sleep in `evaluate`, and keepalive `MaxConnectionAge` = 1m (connection observability).
- `internal/mtls/mtls.go` must stay identical to the kyc and cards copies.
