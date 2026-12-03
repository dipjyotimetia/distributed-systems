# Audit log and four-eyes approval (kyc-service, disputes-service)

Operator actions in `kyc-service` and `disputes-service` are recorded in a
tamper-evident audit log, and the two highest-impact operator decisions need a
second, different operator. Each service keeps its own chain in its own schema
(`kyc.audit_events`, `disputes.audit_events`); neither reads the other's tables.

## Audit log

### Storage

| Table | Purpose |
|---|---|
| `<schema>.audit_events` | Append-only events: `seq`, `hash_alg`, `actor_id`, `actor_roles`, `action`, `subject_type`, `subject_id`, `before_state`, `after_state`, `request_id`, `trace_id`, `occurred_at`, `prev_hash`, `hash`. |
| `<schema>.audit_chain_head` | One row (`id = 1`) holding the last `seq` and `hash`. |

- `hash = HMAC-SHA256(AUDIT_HMAC_KEY, canonical JSON of the event, including
  prev_hash and hash_alg)`. `hash_alg` is stored in the row (currently
  `hmac-sha256-v1`) and is covered by the hash, so the algorithm can change later
  without ambiguity. Canonical JSON has a fixed field order, object keys sorted,
  no insignificant whitespace, UTC microsecond timestamps. The first event's
  `prev_hash` is 64 zeros. Floating-point numbers in `before`/`after` state are
  rejected (use integers, strings or booleans) because their encoding is not
  stable across implementations.
- **The key is a secret, not data.** `AUDIT_HMAC_KEY` (at least 32 bytes) is
  required: kyc-service and the disputes API refuse to start without it, and it is
  never stored in the database. Someone who can only write the database can
  therefore not recompute a valid chain after editing or deleting events. It is
  wired in Compose (`AUDIT_HMAC_KEY`, dev value) and Kubernetes (Secret
  `banking-audit-secret`, key `hmac-key`, dev value; replace out-of-band). The
  disputes worker opens the store without audit support and needs no key. The
  kyc worker needs it: it records automated decisions with a system actor.
  Rotating the key breaks verification of existing events; a rotation needs a new
  `hash_alg` value and a verifier that knows both keys (not built yet).
- An append locks the chain head row (`SELECT ... FOR UPDATE`) inside the
  action's own transaction. Concurrent actions therefore serialise on the chain,
  the chain stays linear, and the audit event commits or rolls back together
  with the state change it describes. Tests append from 10 to 12 goroutines and
  verify the result, including verifying while appends are running.
- A `BEFORE UPDATE OR DELETE` row trigger and a `BEFORE TRUNCATE` statement
  trigger reject changes to `audit_events` with an "append-only" error.
- The audit code is `internal/audit` in each service. It is the same file in
  both modules (each service is its own Go module), apart from `ddl.go`, which
  only kyc-service has: kyc creates its tables in `Store.Migrate` (under a
  Postgres advisory lock so parallel migrations cannot race), while the disputes
  tables live in `kubernetes/overlays/full/schema.sql`.

### What is audited

| Service | Action | Event |
|---|---|---|
| kyc | decision on a case without four-eyes | `kyc.decision.recorded` |
| kyc | first operator approves a high-risk case | `kyc.decision.proposed` |
| kyc | second operator approves / rejects the proposal | `kyc.decision.approved` / `kyc.decision.proposal_rejected` |
| kyc | proposer withdraws (`approve = false` on their own proposal) | `kyc.decision.proposal_withdrawn` |
| kyc | proposer tries to approve their own proposal | `kyc.decision.self_approval_refused` |
| kyc | automated screening completes a case (system actor) | `kyc.screening.completed` |
| disputes | resolve | `dispute.resolved` |
| disputes | resolve with four-eyes on | `dispute.resolution.proposed` |
| disputes | second operator approves / rejects | `dispute.resolution.approved` / `dispute.resolution.rejected` |
| disputes | proposer withdraws | `dispute.resolution.withdrawn` |
| disputes | proposer tries to approve their own proposal | `dispute.resolution.self_approval_refused` |
| disputes | operator requests evidence | `dispute.evidence.requested` |

Scope: the audit covers operator mutations that change KYC or dispute state, and
the automated KYC completion. It does not cover reads (queue, case views, audit
reads), customer actions (applying for KYC, responding to evidence, filing a
dispute), the system escalation, the AI worker's draft, or anything outside these
two services (the ledger has its own records). Refused self-approvals are written
in their own small transaction (the business transaction rolls back). Disputes
`amountMinor` is always in the `after` state of `proposed`, `approved` and
`resolved` events.

`request_id` comes from the `X-Request-Id` header (HTTP) or `x-request-id`
metadata (gRPC); `trace_id` is the active OpenTelemetry trace id.

### Reading and verifying

Both are operator-only (JWT plus the existing operator allowlist,
`KYC_OPERATOR_IDS` / `DISPUTES_OPERATOR_IDS`).

| Route | Result |
|---|---|
| `GET /api/v1/operations/kyc/audit/events?subjectType=&subjectId=&limit=` | kyc-service. Newest events for a subject (`kyc_case` + case UUID). `limit` 1-500, default 100. |
| `GET /api/v1/operations/kyc/audit/verify` | kyc-service. Recomputes the whole chain. |
| `GET /api/v1/operations/disputes/audit/events?...` | disputes-service, same query (`dispute` + dispute id). |
| `GET /api/v1/operations/disputes/audit/verify` | disputes-service, same result. |

The kyc-service routes are defined in `contracts/openapi/kyc-audit.yaml` (generated
server in `backend/kyc-service/internal/auditapi/contract`); the disputes routes are in
`contracts/openapi/disputes.yaml`.

Verify answers `200 {"ok":true,"checked":N,"verifiedAt":"..."}` when intact, and
`409 {"ok":false,"checked":N,"firstBrokenSeq":S,"reason":"...","verifiedAt":"..."}`
at the first broken link.

- Verification reads the chain head and the events in one `REPEATABLE READ`
  read-only transaction, and only events up to the head's `seq`, so appends that
  commit during verification cannot produce a false alarm.
- `/verify` is a full scan, so its result is cached for 10 seconds
  (`httpapi.VerifyInterval`, `auditapi`): repeated calls inside the window return
  the cached report, and `verifiedAt` says when it was computed.
- disputes-service serves the routes on its API port 8080; they are in
  `contracts/openapi/disputes.yaml` (the paths were renamed from
  `/operations/audit/*` to `/operations/disputes/audit/*`; the generated code was
  regenerated with oapi-codegen 2.9.0 and `scripts/check-contract-drift.sh`).
- kyc-service only speaks gRPC, and the gRPC contract was not changed, so the
  kyc routes run on their **own listener**, `KYC_AUDIT_PORT` (default 9093), not
  on the metrics port. When `MTLS_ENABLED=true` it uses the same certificates and
  client-certificate requirement as the gRPC server. The Kubernetes Service
  `banking-kyc` exposes it as port 9093.
- The api-gateway does not route to either service's audit routes (it has no
  KYC or disputes operator routes today), so no gateway route was added.

The verifier reports the first broken link for: a modified event (hash does not
match its content), a rewritten event (the next event's `prev_hash` no longer
matches), a removed or reordered event (sequence gap), and removed tail events
(the chain head no longer matches the last event).

### Limits

- **The service role owns its schema.** The runtime database role in both
  services owns the tables, so `REVOKE UPDATE, DELETE, TRUNCATE` from it would
  not bind it (an owner can re-grant itself, or drop the trigger). The triggers
  stop accidental and application-level changes only. What makes tampering
  detectable is the HMAC: a database-only attacker cannot forge the chain without
  `AUDIT_HMAC_KEY`. An attacker who has both the database role and the key can
  rewrite history, and truncating the whole chain is only caught if the head is
  compared to an external copy.
- Stronger options, not built: a separate owner role that creates the tables
  while the runtime role only gets `INSERT`/`SELECT` on `audit_events` and
  `UPDATE` on the head row; and external anchoring of the chain head hash
  (periodic copy to storage the service role cannot write).
- Verification reads every event; use it on a schedule or on demand. The cache
  stops it being used to force repeated scans.

## Four-eyes approval

### KYC

A KYC case carries no risk score, so risk is a configurable rule over the
document reference, the field the screener keys on.

`KYC_FOUR_EYES_REFERENCES` is a comma-separated, case-insensitive list of
document references classed as high risk. It is empty by default, which keeps
single-operator decisions. It is set explicitly (empty) in Compose and read from
the optional `banking-workflow-config` key `kyc-four-eyes-references` in
Kubernetes. The API and the worker must have the same value.

1. Operator A approves a case whose reference is in the list. The case becomes
   `PENDING_APPROVAL`, a `kyc.pending_approvals` row records A, and **no
   decision row and no Temporal signal** are written.
2. Operator B (a different allowlisted operator) calls `Decide`:
   - `approve = true` makes the case `APPROVED`, stores the decision and signals
     the `reviewKycV1` workflow (`kycDecisionV1`).
   - `approve = false` rejects the proposal; the case returns to `PENDING`
     (the same as disputes, where a rejection leaves the dispute open).
3. Operator A calling `Decide` with `approve = true` on their own proposal gets
   `PERMISSION_DENIED`. A calling with `approve = false` withdraws the proposal
   (`kyc.decision.proposal_withdrawn`); the case returns to `PENDING`.

Rejections never need a second operator. `PENDING_APPROVAL` cases appear in the
operator `Queue`; customers see them as `PENDING`.

**Operator UI.** The KYC queue (`/operations/kyc`) lists proposals in their own
"Awaiting second approval" section with an "Awaiting second approval" badge, the
proposing operator and the proposal time. Other cases stay under "Awaiting review".
The page compares `proposedBy` with the signed-in user's id:

- a different operator sees **Approve** and **Reject proposal** (`Decide` with
  `action = APPROVE_PROPOSAL / REJECT_PROPOSAL`);
- the proposer sees **Withdraw** instead of Approve (`action = WITHDRAW_PROPOSAL`,
  which returns the case to `PENDING`);
- if a self-approval still reaches the server, the `PERMISSION_DENIED` answer (HTTP
  403 from the BFF) on a proposal approval is shown as "You proposed this approval,
  so a different operator must approve it.";
- a stale screen is refused with `FAILED_PRECONDITION` (HTTP 409 from the BFF); the
  page shows "This case changed since you loaded it" and reloads the queue. Any
  other error shows the server's message and also reloads the queue.

**Explicit intent.** The legacy `approve` flag alone is ambiguous: `approve = false`
on a `PENDING` case finalizes `REJECTED`, so a stale Withdraw could reject a
customer. `DecideRequest` therefore has `action` (`DecideAction`) and an optional
`expected_proposed_by`. With a non-zero action `approve` is ignored and the action
is checked against the locked case row: `APPROVE` / `REJECT` need `PENDING`;
`WITHDRAW_PROPOSAL` needs `PENDING_APPROVAL` with the caller as proposer;
`APPROVE_PROPOSAL` / `REJECT_PROPOSAL` need `PENDING_APPROVAL` (and the proposer
named in `expected_proposed_by`, when set). A mismatch is `FAILED_PRECONDITION` and
writes nothing. `DECIDE_ACTION_UNSPECIFIED` keeps the legacy behaviour for existing
callers. The operator UI always sends an action.

The data comes from additive fields on `kyc.v1.Case` (`pending_approval`,
`proposed_by`, `proposed_decision`, `proposed_at`), filled by `Queue` and `Decide`
only: `Apply` and `GetStatus` never set them (and the customer BFF routes strip them),
so customers cannot see proposals. They are set only while the case is
`PENDING_APPROVAL`.
`Queue` reads them with one `LEFT JOIN` on the `kyc.pending_approvals` primary key.
The proposed decision is always `APPROVE`, because only approvals need a second
operator. The decision, the pending
row, the status change and the audit event are one transaction, with the case
row locked.

**Automation cannot skip four-eyes.** The review workflow's screener would
approve a high-risk reference automatically. To prevent that:

- `LoadReference` is an activity (so the workflow stays deterministic: the
  decision comes from an activity result) and returns `REVIEW` for any reference
  in the high-risk list that the screener would approve. A reference the screener
  already rejects stays rejected.
- `Store.Complete` refuses to set `APPROVED` on a high-risk case that has no
  stored second-operator decision (`ErrApprovalRequired`); the activity returns it
  as a non-retryable application error. Automated completion is audited with a
  system actor (`kyc.screening.completed`).

### Disputes

`DISPUTES_FOUR_EYES_THRESHOLD_MINOR` switches four-eyes on. Unset or empty is
off. It is set explicitly (empty) in Compose and read from the optional
`banking-workflow-config` key `disputes-four-eyes-threshold-minor` in Kubernetes.

**When it is set, every resolution needs a second operator, whatever amount is
declared.** The disputes service has no authoritative transaction amount (the
transactions query proto carries none), and an operator-declared `amountMinor`
cannot be trusted to route the approval: a declared low amount would bypass the
control. So the policy fails closed. `amountMinor` on
`POST /api/v1/operations/disputes/{id}/resolve` stays optional and informational,
and is always recorded in the audit `after` state. The configured threshold value
is validated and kept for the follow-up below.

1. Operator A resolves: `202 Accepted`, the case stays `OPEN`/`ESCALATED`,
   `pendingResolution` is set (operators only; the stage is `AWAITING_APPROVAL`),
   and no `signal_outbox` row is queued.
2. Operator B calls `POST .../{id}/resolution/approve`: the case is resolved,
   `resolved_by` is the proposer, the signal is queued and the audit event holds
   both operators. B calling `.../reject` discards the proposal.
3. Operator A calling approve gets `403`. A may call `.../reject` to withdraw,
   but after a withdrawal A resolving again only creates a new proposal; A can
   never resolve single-handedly.
4. Repeating A's identical resolve returns `202` again; a different text, or any
   resolve by another operator while a proposal is pending, returns `409`.

Customer reads never include `pendingResolution`.

## Configuration

| Variable | Service | Default |
|---|---|---|
| `AUDIT_HMAC_KEY` | kyc-service (API and worker), disputes-service (API) | required, at least 32 bytes |
| `KYC_AUDIT_PORT` | kyc-service (API) | `9093` |
| `KYC_FOUR_EYES_REFERENCES` | kyc-service (API and worker) | empty (off) |
| `DISPUTES_FOUR_EYES_THRESHOLD_MINOR` | disputes-service (API) | empty (off) |

Compose sets all of them (the four-eyes ones empty, with comments); Kubernetes
wires the key from `banking-audit-secret` and the four-eyes values from optional
`banking-workflow-config` keys.

## Tests

- Pure unit tests (no database): hash determinism and canonicalisation, float
  rejection, tamper detection (modified, rewritten, deleted, reordered, tail
  removal, wrong key), the same-operator and fail-closed rules, handler wiring,
  operator-allowlist checks, the verify cache.
- Database-gated tests (`KYC_TEST_DATABASE_URL`, `DISPUTES_TEST_DATABASE_URL`):
  full four-eyes flows, audit trails, append-only triggers, concurrent appends,
  verification during appends, tamper detection against a real chain, automation
  never approving a high-risk case. The kyc tests scope their cleanup to their
  own customer ids so packages can run in parallel against one database.

## Follow-ups

- Carry the transaction amount in `transactions.v1.TransactionView` so disputes
  can apply the threshold to an authoritative amount instead of requiring a
  second operator for every resolution. This needs a proto change and
  regeneration, which was out of scope here.
- Key rotation for the audit HMAC, a separate owner role, and external anchoring
  of the chain head (see Limits).
- The disputes operator page does not call the approve/reject routes or show
  `pendingResolution` yet (the KYC queue has a four-eyes UI).
- Route the audit endpoints through the api-gateway if operators need them from
  outside the cluster.
