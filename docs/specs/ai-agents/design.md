# AI agents: agent payments, held-transfer review, ops incident triage

Status: implemented. This file is the shared contract for the three agent
capabilities. Field names, paths, error codes and workflow names here are
normative: the Java, Python and frontend code must match them exactly.

All three follow one rule: **the language model never holds authority.** It can
propose, summarise and cite. Deterministic code decides and enforces, every write
goes through the same paths a human-initiated one does, and a human stays in the
loop for anything the deterministic rules don't fully cover.

## 1. Mandate-bound agent payments

A customer grants the banking agent a *mandate*: a scoped, revocable permission to
pay specific payees from one account, within caps, until an expiry date. The agent
can only propose payments that cite a mandate. transactions-service enforces the
mandate in the same database transaction as the transfer row, so concurrent
payments cannot overspend it.

### 1.1 Data (transactions-service, schema `transactions_service`, migration `V15`)

`agent_mandates`

| column | type | notes |
|---|---|---|
| `id` | uuid pk | |
| `user_id` | bigint not null | owner (JWT subject) |
| `from_account_id` | bigint not null | |
| `payee_account_ids` | bigint[] not null | 1..20 entries, distinct, must not contain `from_account_id` |
| `currency` | char(3) not null | |
| `max_amount_per_payment` | numeric(19,4) not null | > 0 |
| `max_total_amount` | numeric(19,4) not null | >= per-payment cap |
| `max_uses` | int not null | 1..1000 |
| `step_up_threshold` | numeric(19,4) null | payments **above** this need customer confirmation; null = never |
| `valid_until` | timestamptz not null | in the future, at most 366 days ahead |
| `purpose` | varchar(200) not null | |
| `status` | varchar(16) not null | `ACTIVE`, `REVOKED`, `EXHAUSTED`, `EXPIRED` |
| `used_amount` | numeric(19,4) not null default 0 | |
| `used_count` | int not null default 0 | |
| `terms_signature` | varchar(64) not null | hex HMAC over the canonical terms (see 1.3) |
| `created_at`, `updated_at`, `revoked_at` | timestamptz | |

`agent_mandate_payments`: `id` bigserial, `mandate_id` uuid fk, `transaction_id`
bigint, `amount` numeric(19,4), `to_account_id` bigint, `agent_run_id`
varchar(100), `idempotency_key` varchar(255), `created_at`. Unique
(`mandate_id`, `idempotency_key`).

`agent_mandate_events` (append-only; `BEFORE UPDATE OR DELETE` and `BEFORE
TRUNCATE` triggers raise "append-only"): `id` bigserial, `mandate_id` uuid,
`user_id` bigint, `event_type` varchar(40), `detail` jsonb, `agent_run_id`
varchar(100) null, `occurred_at` timestamptz. Event types: `MANDATE_CREATED`,
`MANDATE_REVOKED`, `MANDATE_EXHAUSTED`, `MANDATE_EXPIRED`,
`CONFIRMATION_ISSUED`, `PAYMENT_EXECUTED`, `PAYMENT_REFUSED` (detail holds the
error code). Refusals are written in their own transaction (`REQUIRES_NEW`) so
they survive the rollback of the refused payment.

### 1.2 HTTP API (transactions-service, `contracts/openapi/transactions.yaml`, tag `agent-mandates`)

All money values are decimal **strings** (like `MovementMoney.amount`). All
endpoints need the customer JWT and only ever see the caller's own mandates (a
foreign mandate is 404, not 403). Errors are `application/problem+json` with a
`code` property, as elsewhere in the service.

| Method / path | Purpose |
|---|---|
| `POST /api/v1/transactions/mandates` | Create. Body `MandateCreateRequest`. 201 `Mandate`. |
| `GET /api/v1/transactions/mandates` | List own mandates, newest first. 200 `Mandate[]`. |
| `GET /api/v1/transactions/mandates/{mandateId}` | 200 `Mandate`. |
| `POST /api/v1/transactions/mandates/{mandateId}/revoke` | 200 `Mandate` (idempotent on an already revoked mandate). |
| `POST /api/v1/transactions/mandates/{mandateId}/confirmations` | Customer step-up. Body `MandateConfirmationRequest`. 201 `MandateConfirmation`. |
| `POST /api/v1/transactions/mandates/{mandateId}/payments` | Agent payment. Header `Idempotency-Key` required. Body `AgentPaymentRequest`. 201 `TransactionRecord` (the existing transaction response; may be `HELD`). An idempotent replay returns 200 with the original record and counts nothing twice. |
| `GET /api/v1/transactions/mandates/{mandateId}/payments` | 200 `MandatePayment[]`. |

Schemas:

```yaml
MandateCreateRequest:
  required: [fromAccountId, payeeAccountIds, currency, maxAmountPerPayment, maxTotalAmount, maxUses, validUntil, purpose]
  fromAccountId: int64
  payeeAccountIds: int64[]          # 1..20
  currency: string                  # ISO 4217, 3 letters
  maxAmountPerPayment: string       # decimal > 0
  maxTotalAmount: string            # decimal >= maxAmountPerPayment
  maxUses: int32                    # 1..1000
  stepUpThreshold: string | null    # decimal >= 0
  validUntil: date-time
  purpose: string                   # 1..200
Mandate:
  id: uuid
  fromAccountId, payeeAccountIds, currency, maxAmountPerPayment, maxTotalAmount,
  maxUses, stepUpThreshold, validUntil, purpose      # as above
  status: ACTIVE | REVOKED | EXHAUSTED | EXPIRED
  usedAmount: string
  usedCount: int32
  remainingAmount: string
  createdAt: date-time
  revokedAt: date-time | null
MandateConfirmationRequest:
  required: [toAccountId, amount, agentRunId]
  toAccountId: int64
  amount: string
  agentRunId: string                # 1..100
MandateConfirmation:
  confirmationToken: string
  expiresAt: date-time              # 5 minutes after issue
AgentPaymentRequest:
  required: [toAccountId, amount, currency, agentRunId]
  toAccountId: int64
  amount: string
  currency: string
  description: string | null        # <= 200
  agentRunId: string                # 1..100, the Temporal workflow id
  confirmationToken: string | null
MandatePayment:
  transactionId: int64
  toAccountId: int64
  amount: string
  agentRunId: string
  createdAt: date-time
```

Payment checks, in order, inside one transaction holding `SELECT ... FOR
UPDATE` on the mandate row:

| Check | Status | `code` |
|---|---|---|
| mandate not found / not the caller's | 404 | `MANDATE_NOT_FOUND` |
| stored terms don't match `terms_signature` | 409 | `MANDATE_TAMPERED` |
| `valid_until` passed (mandate is set to `EXPIRED`) | 409 | `MANDATE_EXPIRED` |
| status is not `ACTIVE` | 409 | `MANDATE_INACTIVE` |
| `toAccountId` not in `payee_account_ids` | 422 | `MANDATE_PAYEE_NOT_ALLOWED` |
| currency differs | 422 | `MANDATE_CURRENCY_MISMATCH` |
| amount > per-payment cap | 422 | `MANDATE_AMOUNT_EXCEEDED` |
| `used_amount + amount > max_total_amount` | 422 | `MANDATE_TOTAL_EXCEEDED` |
| `used_count + 1 > max_uses` | 409 | `MANDATE_USES_EXHAUSTED` |
| amount > `step_up_threshold` and no confirmation token | 428 | `MANDATE_STEP_UP_REQUIRED` |
| token invalid, expired, or bound to another mandate/payee/amount/run | 422 | `MANDATE_CONFIRMATION_INVALID` |

The transfer itself then runs through the existing transfer path (ownership of
the source account, fraud, limits, holds, outbox, idempotency), so all its
existing errors still apply. A transfer that comes back `HELD` still counts
against the mandate.

**As built: reserve, transfer, settle.** The existing transfer path cannot run
inside the caller's transaction: `MovementCoordinator` commits its decision,
ledger and outbox steps in their own `REQUIRES_NEW` transactions around the
ledger gRPC call. Holding the mandate lock across that call would pin a
connection for the whole ledger round trip. So a payment runs in three steps:

1. **Admit** (one transaction, mandate row `FOR UPDATE`): verify the signature,
   run every check above, insert the `agent_mandate_payments` row with
   `transaction_id` NULL and `claimed_at = now()`, bump the counters, and set
   `EXHAUSTED` at a cap. Commit.
2. **Transfer**: the unchanged `TransactionService.transfer` with the caller's
   `Idempotency-Key`. No lock is held.
3. **Settle** (mandate locked again): on success set `transaction_id` and write
   `PAYMENT_EXECUTED`. On a definite failure (no transaction row exists for the
   key) delete the reservation, give the counters back, and write
   `PAYMENT_REFUSED`.

Failure modes err towards over-counting: if the process dies or the outcome is
unknown, the reservation stays. A retry with the same key settles against the
existing transaction instead of moving money again. A reservation still being
worked on (claimed less than 60 s ago, no transaction yet) answers 503
`PAYMENT_IN_PROGRESS`. After that a retry takes it over, or releases it if the
mandate was revoked or expired. CHECK constraints (`used_amount <=
max_total_amount`, `used_count <= max_uses`) are the database backstop.

Codes added while building:

| Status | `code` | When |
|---|---|---|
| 422 | `MANDATE_INVALID` | create request breaks a rule in 1.1 |
| 400 | `INVALID_INPUT` | malformed payment request |
| 409 | `IDEMPOTENCY_KEY_REUSED` | same key, different payment |
| 503 | `PAYMENT_IN_PROGRESS` | see above; safe to retry |

Because `EXHAUSTED` is set when a cap is reached, a payment against a used-up
mandate normally gets `MANDATE_INACTIVE`. `MANDATE_USES_EXHAUSTED` remains as a
guard for a status that lags its counters. Confirmation tokens are not
single-use. They are bound to mandate, user, payee, amount and run, and expire
after 5 minutes.

### 1.3 Signing

`K = HMAC-SHA256(MOVEMENT_SECRET, "agent-mandate-v1")` (domain-separated subkey;
no new secret, no fallback when `MOVEMENT_SECRET` is missing).

- `terms_signature = hex(HMAC-SHA256(K, canonical))`, where `canonical` is
  `v1|{id}|{userId}|{fromAccountId}|{sorted payee ids joined by ","}|{currency}|{maxAmountPerPayment plain, scale 4}|{maxTotalAmount}|{maxUses}|{stepUpThreshold or "-"}|{validUntil epoch seconds}`.
- Confirmation token: `base64url(payload) + "." + base64url(HMAC(K, payload))`
  where payload is the JSON `{"v":1,"m":mandateId,"u":userId,"to":toAccountId,"a":"<amount scale 4>","r":agentRunId,"exp":<epoch seconds>}`.
  Compare in constant time.

Threat model: this protects against the model misbehaving (prompt injection,
hallucinated payees or amounts) and against someone with database write access
widening a mandate. It does not protect against a compromised ai-worker, which
holds the customer's JWT for the length of a run, just as the read-only tools
already do.

### 1.4 Agent side (ai-service / ai-worker, `ai-banking` queue)

New agent tools, added to `ALLOWED_TOOLS`. `BLOCKED_TOOLS` stays as it is:

- `list_mandates()`: read-only, `GET /mandates`.
- `propose_payment(mandate_id, to_account_id, amount, currency, description)`:
  starts child workflow `agentPaymentV1` (parent close policy `ABANDON`) with
  workflow id `agent-pay-u{userId}-{uuid4 from workflow.uuid4()}` and returns its
  id and initial status to the model. It never executes the transfer itself.

Workflow `agentPaymentV1` (`AgentPaymentInput` → `AgentPaymentResult`):

1. Activity `getMandate`. Pre-check the same rules as 1.2 locally and end as
   `REFUSED` with the code when a rule fails, so the customer gets a clear answer
   before any confirmation prompt. The server re-checks everything.
2. If `stepUpThreshold` is set and amount > it: status `AWAITING_CONFIRMATION`,
   wait for signal `confirmPaymentV1 {confirmationToken, authToken}` or
   `rejectPaymentV1 {}`, or the timeout `AGENT_PAYMENT_CONFIRM_TIMEOUT_SECONDS`
   (default 900). Results: `REJECTED_BY_CUSTOMER` or `EXPIRED`.
3. Activity `executeMandatePayment`: `POST /mandates/{id}/payments` with
   `Idempotency-Key: agentpay:{workflowId}`. Retries on 5xx and connection errors
   are safe because of that key. A 4xx is non-retryable and ends the workflow as
   `REFUSED` with the problem `code`.
4. Final status `EXECUTED` (transaction completed or pending) or `HELD`, with the
   `transactionId`.

Query `status` returns `AgentPaymentStatus`: `{workflowId, status, mandateId,
toAccountId, amount, currency, description, reason, transactionId, createdAt}`.

ai-service HTTP (`contracts/openapi/ai.yaml`, tag `agent-payments`, customer JWT;
a workflow whose id is not `agent-pay-u{callerId}-...` is 404):

| Method / path | Purpose |
|---|---|
| `GET /api/v1/agent/payments` | The caller's agent payments, running ones first: Temporal visibility query on `WorkflowType` and the `agent-pay-u{id}-` id prefix. 200 `AgentPaymentStatus[]`. |
| `GET /api/v1/agent/payments/{workflowId}` | 200 `AgentPaymentStatus`. |
| `POST /api/v1/agent/payments/{workflowId}/confirm` | ai-service calls `POST .../confirmations` with the **caller's** JWT, then signals `confirmPaymentV1` with the token and that JWT. 202 `AgentPaymentStatus`. 409 if not awaiting confirmation. |
| `POST /api/v1/agent/payments/{workflowId}/reject` | Signals `rejectPaymentV1`. 202. |

Fixture mode (`AI_PROVIDER_MODE=fixture`) must let a test drive the whole flow
without a live LLM: a fixture response that emits a `propose_payment` tool call
when the user message contains "pay".

## 2. Held-transfer review agent

transactions-service already holds large transfers and withdrawals (`HELD`) for an
operator, and publishes a `transaction-events` record with `status = "HELD"`. The
agent investigates each held transfer and attaches an advisory review that the
operator sees next to the Release / Reject buttons. **It never releases or
rejects.**

### 2.1 Internal reviewer token (transactions-service)

New `AiReviewerInternalTokens`, modelled on `OpenBankingInternalTokens`:

- Secret `AI_REVIEWER_INTERNAL_SECRET`: at least 32 bytes and not equal to the
  JWT secret, otherwise no such token is accepted (optional; never fails startup).
- HS256 JWT, `iss = "ai-worker"`, `aud = "ai-review-internal"`, claim
  `roles = ["AI_REVIEWER"]`, `exp - iat <= 120s`, 30 s clock skew.
- Accepted only for exactly
  `GET /api/v1/transactions/admin/{id}/review-context` and
  `PUT /api/v1/transactions/admin/{id}/ai-review`.

### 2.2 HTTP API (`transactions.yaml`, tag `transaction-admin`)

| Method / path | Who | Purpose |
|---|---|---|
| `GET /api/v1/transactions/admin/{id}/review-context` | ADMIN or AI_REVIEWER | 200 `HeldReviewContext` |
| `PUT /api/v1/transactions/admin/{id}/ai-review` | AI_REVIEWER only | Upsert. Body `HeldAiReviewRequest`. 200 `HeldAiReview`. 409 `NOT_HELD` if the transaction is no longer `HELD`. |
| `GET /api/v1/transactions/admin/{id}/ai-review` | ADMIN | 200 `HeldAiReview`, 404 when none. |
| `GET /api/v1/transactions/admin/held?limit=&beforeId=` | ADMIN only (the reviewer token is not accepted) | 200 `HeldTransferList`: HELD transactions newest first by id, one LEFT JOIN with `held_ai_reviews`. `limit` 1..200 (default 50, else 400); `beforeId` returns ids below it. |

```yaml
HeldReviewContext:
  transaction: TransactionRecord
  customerStats:
    lookbackDays: int32            # 90
    completedCount: int32
    completedTotal: string
    medianAmount: string | null
    maxAmount: string | null
    heldCount: int32               # excluding this one
    cancelledCount: int32
    last24hCount: int32
    last24hTotal: string
    payeePriorTransfers: int32     # completed transfers to the same destination account
    accountAgeDays: int32 | null   # days since the user's first transaction; null if unknown
HeldAiReviewRequest:
  required: [riskLevel, recommendation, summary, indicators, workflowId]
  riskLevel: LOW | MEDIUM | HIGH
  recommendation: RELEASE | REJECT | ESCALATE
  summary: string                  # 1..2000
  indicators: [{code: string (1..64), detail: string (1..300)}]   # 0..20
  model: string | null
  promptVersion: string | null
  workflowId: string
HeldAiReview: HeldAiReviewRequest + {transactionId: int64, createdAt: date-time, updatedAt: date-time}
HeldAiReviewSummary: {riskLevel, recommendation, updatedAt: date-time}
HeldTransferListItem: {transaction: TransactionResponse, aiReview: HeldAiReviewSummary | null}   # null: no review row yet
HeldTransferList: {items: HeldTransferListItem[], nextBeforeId: int64 | null}   # pass as beforeId for the next page
```

Table `held_ai_reviews` (migration `V16`): `transaction_id` bigint pk, the fields
above (`indicators` jsonb), timestamps.

### 2.3 Agent side (ai-worker)

- Kafka consumer in the ai-worker process, enabled by `AI_HELD_REVIEW_ENABLED`
  (`true` in Compose, default `false`). Topic `transaction-events`, group
  `ai-held-review`, bootstrap `KAFKA_BOOTSTRAP_SERVERS`. It decodes Confluent wire
  format Avro (magic byte 0, 4-byte schema id, body) with
  `contracts/avro/transaction-event.avsc` as the reader schema, or JSON when
  `KAFKA_VALUE_FORMAT=json`. A record with `status == "HELD"` starts workflow
  `heldTransferReviewV1` with id `held-review-{transaction_id}`. Start conflicts
  (already started) are treated as success, which makes redelivery harmless.
  Offsets are committed after the start succeeds.
- Workflow `heldTransferReviewV1`:
  1. activity `getHeldReviewContext` (mints a reviewer token per call);
  2. deterministic indicators in workflow code: `AMOUNT_ABOVE_HISTORY`
     (amount > 3x median or > max), `NEW_PAYEE` (payeePriorTransfers == 0),
     `HIGH_VELOCITY` (last24hCount >= 5), `NO_HISTORY` (completedCount == 0),
     `PRIOR_HOLDS` (heldCount + cancelledCount >= 2). Risk level from those: 0 →
     LOW, 1–2 → MEDIUM, 3+ → HIGH. Recommendation: LOW → RELEASE, MEDIUM → ESCALATE,
     HIGH → REJECT. **The model cannot change risk level or recommendation.**
  3. `llmComplete` writes the plain-language `summary` from the indicators and
     stats (structured output validated; the guardrail runs on it; on failure a
     deterministic template is used);
  4. activity `saveHeldAiReview`. A 409 `NOT_HELD` ends the workflow quietly.

## 3. Ops incident triage copilot

Prometheus fires an alert → Alertmanager → ai-service webhook → Temporal workflow
that collects read-only evidence and writes an incident brief for the on-call
engineer.

- Compose: an `alertmanager` service (pinned `prom/alertmanager` image) with
  `config/alertmanager.yml`. Prometheus gets an `alerting:` block pointing at it,
  and the existing rule files are loaded. Kubernetes: the same under
  `kubernetes/observability/`.
- Webhook `POST /api/v1/ops/alerts` on ai-service accepts the Alertmanager v4
  webhook payload. Auth: `Authorization: Bearer <OPS_WEBHOOK_TOKEN>`, compared in
  constant time, 401 otherwise. If the token is unset the endpoint returns 503.
  For each alert with `status == "firing"` it starts `opsIncidentTriageV1` with id
  `ops-incident-{fingerprint}-{startsAt epoch}`, so duplicates collapse. 202
  `{"started": [ids], "skipped": n}`.
- Workflow `opsIncidentTriageV1`: activities `queryPrometheus` (instant queries
  built from a fixed template set keyed by the alert's `service`/`job` label: `up`,
  5xx rate, p95 latency, outbox backlog, circuit-breaker state), `findErrorTraces`
  (Jaeger `GET /api/traces` with `tags={"error":"true"}`, last 15 minutes, up to 5),
  `findErrorLogs` (Loki `query_range` with `|= "ERROR"`, up to 20 lines). Only GET
  requests, only to the configured `PROMETHEUS_URL`, `JAEGER_QUERY_URL` and
  `LOKI_URL`. No user-controlled query text: label values are validated against
  `^[a-zA-Z0-9_.:-]{1,64}$` before they are put into a query. Then `llmComplete`
  writes the brief (guardrail applied; deterministic fallback). The result
  `IncidentBrief` is `{incidentId, alertName, severity, service, startsAt,
  summary, likelyCause, evidence: [{source, title, detail, link}], suggestedRunbook:
  [string], generatedAt}`. Runbook steps are suggestions only; the copilot runs no
  commands.
- Reads (ADMIN JWT): `GET /api/v1/ops/incidents` (recent incidents from Temporal
  visibility, status and brief where finished) and `GET
  /api/v1/ops/incidents/{incidentId}` (the brief from the workflow result).

## 4. Configuration summary

| Variable | Where | Default |
|---|---|---|
| `AI_REVIEWER_INTERNAL_SECRET` | transactions-service, ai-worker | dev value in Compose and K8s secret |
| `AI_HELD_REVIEW_ENABLED` | ai-worker | `false` (Compose: `true`) |
| `AGENT_PAYMENTS_ENABLED` | ai-service, ai-worker | `true`; `false` removes the payment tools and makes the endpoints 503 |
| `AGENT_PAYMENT_CONFIRM_TIMEOUT_SECONDS` | ai-worker | `900` |
| `OPS_WEBHOOK_TOKEN` | ai-service, alertmanager | dev value in Compose |
| `PROMETHEUS_URL`, `JAEGER_QUERY_URL`, `LOKI_URL` | ai-worker | Compose service URLs |
