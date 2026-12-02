# Audit log and four-eyes approval (kyc-service, disputes-service)

Operator actions in `kyc-service` and `disputes-service` are recorded in a
tamper-evident audit log, and the two highest-impact operator decisions need a
second, different operator. Each service keeps its own chain in its own schema
(`kyc.audit_events`, `disputes.audit_events`); neither reads the other's tables.

## Audit log

### Storage

| Table | Purpose |
|---|---|
| `<schema>.audit_events` | Append-only events: `seq`, `actor_id`, `actor_roles`, `action`, `subject_type`, `subject_id`, `before_state`, `after_state`, `request_id`, `trace_id`, `occurred_at`, `prev_hash`, `hash`. |
| `<schema>.audit_chain_head` | One row (`id = 1`) holding the last `seq` and `hash`. |

- `hash = SHA-256(canonical JSON of the event, including prev_hash)`. Canonical
  JSON has a fixed field order, object keys sorted, no insignificant whitespace,
  UTC microsecond timestamps. The first event's `prev_hash` is 64 zeros.
- An append locks the chain head row (`SELECT ... FOR UPDATE`) inside the
  action's own transaction. Concurrent actions therefore serialise on the chain,
  the chain stays linear, and the audit event commits or rolls back together
  with the state change it describes. Tests append from 10 to 12 goroutines and
  verify the result.
- A `BEFORE UPDATE OR DELETE` row trigger and a `BEFORE TRUNCATE` statement
  trigger reject changes to `audit_events` with an "append-only" error.
- The audit code is `internal/audit` in each service. It is the same file in
  both modules (each service is its own Go module), apart from `ddl.go`, which
  only kyc-service has: kyc creates its tables in `Store.Migrate`, while the
  disputes tables live in `kubernetes/overlays/full/schema.sql` with the rest of
  the disputes schema.

### What is audited

| Service | Action | Event |
|---|---|---|
| kyc | decision on a case without four-eyes | `kyc.decision.recorded` |
| kyc | first operator approves a high-risk case | `kyc.decision.proposed` |
| kyc | second operator approves / rejects the proposal | `kyc.decision.approved` / `kyc.decision.proposal_rejected` |
| kyc | proposer tries to approve their own proposal | `kyc.decision.self_approval_refused` |
| disputes | resolve | `dispute.resolved` |
| disputes | resolve above the threshold | `dispute.resolution.proposed` |
| disputes | second operator approves / rejects | `dispute.resolution.approved` / `dispute.resolution.rejected` |
| disputes | proposer withdraws | `dispute.resolution.withdrawn` |
| disputes | proposer tries to approve their own proposal | `dispute.resolution.self_approval_refused` |
| disputes | operator requests evidence | `dispute.evidence.requested` |

Refused self-approvals are written in their own small transaction (the business
transaction rolls back). Customer actions (applying for KYC, responding to
evidence), the system escalation and the AI worker's draft are not operator
mutations and are not audited here.

`request_id` comes from the `X-Request-Id` header (HTTP) or `x-request-id`
metadata (gRPC); `trace_id` is the active OpenTelemetry trace id.

### Reading and verifying

Both are operator-only (JWT plus the existing operator allowlist,
`KYC_OPERATOR_IDS` / `DISPUTES_OPERATOR_IDS`).

| Route | Result |
|---|---|
| `GET /api/v1/operations/audit/events?subjectType=&subjectId=&limit=` | Newest events for a subject (`kyc_case` + case UUID, `dispute` + dispute id). `limit` 1-500, default 100. |
| `GET /api/v1/operations/audit/verify` | Recomputes the whole chain. `200 {"ok":true,"checked":N}` when intact; `409 {"ok":false,"checked":N,"firstBrokenSeq":S,"reason":"..."}` at the first broken link. |

disputes-service serves them on its API port 8080 and they are in
`contracts/openapi/disputes.yaml`. kyc-service only speaks gRPC, and the gRPC
contract was not changed, so the same two routes are mounted on its HTTP port
(`METRICS_PORT`, default 9092, next to `/metrics`). The api-gateway does not
route to either yet.

The verifier reports the first broken link for: a modified event (hash does not
match its content), a rewritten event with a recomputed hash (the next event's
`prev_hash` no longer matches), a removed or reordered event (sequence gap), and
removed tail events (the chain head no longer matches the last event).

### Limits

- The trigger stops accidental and application-level changes. The service role
  owns its schema and could drop the trigger; the verifier is what catches such a
  change. For stronger guarantees, copy the chain head hash to storage the
  service role cannot write, and grant the service role only `INSERT`/`SELECT`
  on `audit_events` with a separate owner role.
- Verification reads every event; run it on a schedule or on demand, not per
  request.

## Four-eyes approval

### KYC

A KYC case carries no risk score, so risk is a configurable rule over the
document reference, the field the screener keys on.

`KYC_FOUR_EYES_REFERENCES` is a comma-separated, case-insensitive list of
document references classed as high risk. It is empty by default, which keeps
single-operator decisions.

1. Operator A approves a case whose reference is in the list. The case becomes
   `PENDING_APPROVAL`, a `kyc.pending_approvals` row records A, and **no
   decision row and no Temporal signal** are written.
2. Operator B (a different allowlisted operator) calls `Decide`:
   - `approve = true` makes the case `APPROVED`, stores the decision and signals
     the `reviewKycV1` workflow (`kycDecisionV1`).
   - `approve = false` rejects the proposal; the case returns to `PENDING`.
3. Operator A calling `Decide` on their own proposal gets `PERMISSION_DENIED`.

Rejections never need a second operator. `PENDING_APPROVAL` cases appear in the
operator `Queue`; customers see them as `PENDING`. The decision, the pending
row, the status change and the audit event are one transaction, with the case
row locked.

### Disputes

`DISPUTES_FOUR_EYES_THRESHOLD_MINOR` is an amount in minor units (cents). Unset
disables four-eyes. A resolution **strictly above** the threshold needs a second
operator.

The transactions query used by disputes returns no amount (its proto has no
amount field and the proto was not changed), so the amount is the figure the
resolving operator declares as `amountMinor` on
`POST /api/v1/operations/disputes/{id}/resolve`. When a threshold is configured
an undeclared amount counts as above it. Until the transaction amount is
available server-side, an operator can understate the amount, so this is a
control against mistakes and unilateral large resolutions, not against a
colluding or malicious single operator.

1. Operator A resolves above the threshold: `202 Accepted`, the case stays
   `OPEN`/`ESCALATED`, `pendingResolution` is set (operators only; the stage is
   `AWAITING_APPROVAL`), and no `signal_outbox` row is queued.
2. Operator B calls `POST .../{id}/resolution/approve`: the case is resolved,
   `resolved_by` is the proposer, the signal is queued and the audit event holds
   both operators. B calling `.../resolution/reject` discards the proposal.
3. Operator A calling approve gets `403`. A may call `.../reject` to withdraw.
4. Repeating A's identical resolve returns `202` again; a different text, or any
   resolve by another operator while a proposal is pending, returns `409`.

Customer reads never include `pendingResolution`.

## Configuration

| Variable | Service | Default |
|---|---|---|
| `KYC_FOUR_EYES_REFERENCES` | kyc-service (API) | empty (off) |
| `DISPUTES_FOUR_EYES_THRESHOLD_MINOR` | disputes-service (API) | unset (off) |

Neither variable is set in Compose or Kubernetes yet; both default to the
previous single-operator behaviour.

## Tests

- Pure unit tests (no database): hash determinism and canonicalisation, tamper
  detection (modified, rewritten, deleted, reordered, tail removal), the
  threshold and same-operator rules, handler wiring, operator-allowlist checks.
- Database-gated tests (`KYC_TEST_DATABASE_URL`, `DISPUTES_TEST_DATABASE_URL`):
  full four-eyes flows, audit trails, append-only triggers, concurrent appends,
  tamper detection against a real chain.

## Follow-ups

- Frontend operator routes do not call the approve/reject routes or show
  `PENDING_APPROVAL` / `pendingResolution` yet.
- Route the audit endpoints through the api-gateway.
- Carry the transaction amount in `transactions.v1.TransactionView` so disputes
  can decide the threshold without trusting the operator-declared amount.
