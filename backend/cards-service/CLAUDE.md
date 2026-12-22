# cards-service (Go, gRPC)

- Layout: `cmd/cards`, `internal/service` (IssueCard/ListCards/Authorize), `internal/ledger` (ledger client + HMAC signing), `internal/store` (`Migrate` at startup), `gen/{cards,ledger}/v1`.
- Test: `go test ./...` (no DB needed). The store test needs `CARDS_TEST_DATABASE_URL=postgres://...` and skips silently without it.
- Env: `JWT_SECRET` (≥32 bytes, required, no default), `MOVEMENT_SECRET` (≥32 bytes), `CARD_DEFAULT_MCC` (four digits, default `5999`). Authorize uses `merchant_category` when the caller sends four digits, otherwise `CARD_DEFAULT_MCC`. `/api/v1/health` on `METRICS_PORT` pings the DB (503 on failure).
- **Docker build context is `backend/`**, because `go.mod` has `replace` directives to `../fraud-service` and `../kyc-service` for their `gen/` packages.
- Generated `gen/` comes from `contracts/proto/{cards,ledger}`. The commands are in `scripts/check-contract-drift.sh`. Frontend TS comes from `scripts/frontend-proto.sh`.
- DB: schema `cards`, role `cards_service_user` (`kubernetes/base/database/cards-bootstrap.sql`).

## Invariants
- **PCI scope:** cards are token + last four only. `internal/service/pci_scope_test.go` fails if PAN/CVV/expiry/PIN-like fields appear. Never add them.
- Issuing requires KYC `APPROVED` and account ownership (`GetAccount`). The caller's `Authorization` is forwarded to kyc and ledger. `Card.issued_at` is the row's `created_at` as RFC3339 UTC. It is not an expiry.
- Authorize is idempotent on `(card_token, idempotency_key)`. The ledger operation id (= authorization id) is UUIDv5 of card token + key under a fixed namespace (`service.OperationID`); never change the namespace. The key is claimed first (row `PENDING` with a 30s lease) → `LEDGER` after fraud approves → `FINAL`. A concurrent attempt gets `Aborted` while the lease is live; an expired or released lease is resumed with the same operation id.
- Ledger flow is RESERVE → COMMIT → COMPENSATE. COMPENSATE only follows a COMMIT *refusal*. On an ambiguous error (Unavailable/DeadlineExceeded/Internal/Unknown/Canceled) the row stays unfinished and the client retries; the ledger replays RESERVE/COMMIT of one operation idempotently. An unfinished row that is never retried keeps its hold.
- Fraud is **fail-closed** here (error → `Unavailable`). It gets `TransactionType=CARD_PURCHASE` and the authorization's merchant category (`CARD_DEFAULT_MCC` when the caller omits one). There is no magic merchant value. An approval keeps the screener's reason; a blank reason stays `approved`. A decline still keeps the screener's reason. A retry with a different category reuses the idempotency key and is refused.
- `SetCardStatus` is `ACTIVE` or `FROZEN`. A frozen card refuses a new authorization (`FailedPrecondition`, "card is frozen") before a row is claimed. A retry of a finished (`FINAL`) authorization returns its outcome, and one that already reached the ledger (`LEDGER`) still settles, so a freeze does not strand a ledger hold. A retry of a `PENDING` one (never screened through to the ledger) is refused like a new one and its lease released. `status` is lifecycle, not cardholder data.
- `internal/ledger` has HMAC golden vectors (`TestSignGoldenVectors`) for the canonical string checked by accounts-service `LedgerGrpcService`.
- The merchant is sent as `from_narrative`, so it is on the customer's statement. It is part of the signed string.
- `MOVEMENT_SECRET` ≥32 bytes, separate from `JWT_SECRET`. The signature goes in `x-movement-signature`.
- `internal/mtls/mtls.go` must stay identical to the fraud and kyc copies.
