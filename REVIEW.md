# Review instructions

Failure in this repo means money moves twice, moves without a ledger entry, or is lost; or one customer sees or changes another customer's data. Either is always Important.

- A claim about behaviour needs a file and a line as evidence.
- If a bug is part of a pattern, say so and list every place, so every case gets fixed.
- When money-movement code changes (ledger gRPC, movement HMAC, outbox, idempotency, card authorization, payment posting), check it against the invariants in `.claude/skills/money-movement-change/SKILL.md`. The atomic outbox write and idempotency-key handling are where retries go wrong.
- When a service handles a request, check it validates the JWT and scopes data to the caller. The gateway is not the only way in (the frontend calls KYC and cards over gRPC directly).
- When `contracts/` changes, check the generated code was regenerated, not hand-edited, and that the change is backwards compatible for existing producers and consumers.
- When a Temporal workflow changes, check it stays replay-safe (`workflow.GetVersion` around changed logic).
- A new secret must not fall back to a default or to another secret (`MOVEMENT_SECRET` ≠ `JWT_SECRET`).
- Skip lockfiles, generated code (`gen/`, `generated/`, `frontend/src/gen/`), and anything CI already checks (formatting, lint, version sync).
- Style and naming are a Nit. Report five of those at most.
