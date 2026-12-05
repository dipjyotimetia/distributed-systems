# cards-service (Go, gRPC)

- Layout: `cmd/cards`, `internal/service` (IssueCard/ListCards/Authorize), `internal/ledger` (ledger client + HMAC signing), `internal/store` (`Migrate` at startup), `gen/{cards,ledger}/v1`.
- Test: `go test ./...` (no DB needed).
- **Docker build context is `backend/`**, because `go.mod` has `replace` directives to `../fraud-service` and `../kyc-service` for their `gen/` packages.
- Generated `gen/` comes from `contracts/proto/{cards,ledger}`. The commands are in `scripts/check-contract-drift.sh`. Frontend TS comes from `scripts/frontend-proto.sh`.
- DB: schema `cards`, role `cards_service_user` (`kubernetes/base/database/cards-bootstrap.sql`).

## Invariants
- **PCI scope:** cards are token + last four only. `internal/service/pci_scope_test.go` fails if PAN/CVV/expiry/PIN-like fields appear. Never add them.
- Issuing requires KYC `APPROVED` and account ownership (`GetAccount`). The caller's `Authorization` is forwarded to kyc and ledger.
- Authorize is idempotent on `(card_token, idempotency_key)`. Ledger flow is RESERVE → COMMIT → COMPENSATE. On ledger unavailability nothing is stored, so the client can retry.
- Fraud is **fail-closed** here (error → `Unavailable`).
- `MOVEMENT_SECRET` ≥32 bytes, separate from `JWT_SECRET`. The signature goes in `x-movement-signature`.
- `internal/mtls/mtls.go` must stay identical to the fraud and kyc copies.
