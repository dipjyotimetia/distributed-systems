# Sagas: orchestration, choreography and compensation

This system coordinates multi-step work in two ways, and no step uses a distributed transaction (two-phase commit). Each service commits to its own database. Anything that crosses a service boundary is either an orchestrated workflow with explicit retries and compensation, or an event whose consumers react on their own.

| Style | Used for | Mechanism |
|---|---|---|
| Orchestration | Disputes, KYC review, payments, statement exports, AI research | Temporal workflows. One workflow owns the sequence, timers and retries. |
| Orchestration (database-driven state machine) | Customer movements (deposit, withdrawal, transfer via `POST /api/v1/movements`) | `CustomerMovements` in transactions-service advances a staged row per movement (`SCREENING`, `RESERVE`, `POST`, then `POSTED` or `REJECTED`) against the accounts ledger. The legacy `/transactions` path uses `MovementCoordinator` instead (see below). |
| Choreography | Notifications, analytics, any external consumer | Transactional outbox, Kafka (Avro), independent consumers. |

## Orchestration with Temporal

One shared Temporal server runs in Compose and Kubernetes. The pattern in every case: write the domain state and start the workflow together, pass only IDs through the workflow, and reload state in activities. Workflows therefore stay small, and a replayed or restarted workflow reads the current database state instead of stale payloads.

| Domain | Task queue / workflow | What the workflow does | Failure and compensation |
|---|---|---|---|
| Disputes | `disputes-escalation` (disputes-worker), `investigateDisputeV1` | The current workflow loops on the `advanceInvestigationV1` activity. Between iterations it waits for the `caseChangedV1` signal (sent from `disputes.signal_outbox`) or a timer for the case's next deadline, and ends when the case is resolved. The older `escalateDispute` workflow (sleep until the escalation deadline, then run `escalate`) is the legacy path for cases started before it. Starts come from `disputes.workflow_outbox` under workflow ID `dispute-<caseId>` with duplicate starts rejected. | Starts and signals are idempotent. The case row in Postgres is the source of truth, and each loop iteration reloads it. A lost signal is covered by the deadline timer and the next signal for a higher revision. |
| Disputes research | `ai-banking` (ai-worker), `disputeResearchV1` | While advancing a case, the disputes worker starts `disputeResearchV1` as a separate workflow `dispute-ai-<caseId>` on the `ai-banking` queue, only when the case still needs an AI draft. It gathers read-only banking facts over gRPC and drafts a recommendation. | Read-only: nothing to undo. The reuse policy is `ALLOW_DUPLICATE_FAILED_ONLY`, so a failed run can be started again while a completed one is not repeated. |
| KYC | `kyc-review` (kyc-worker), signal `kycDecisionV1` | Holds a review until an operator decision arrives as a signal. | The decision is committed in Postgres before the signal is sent. The workflow rechecks the database on a timer (`DecisionRecheckInterval`), so a lost signal is recovered. |
| Statements | `accounts-statement-exports` (statement-worker, `statementExportV1`) | Generates an export (`recoverOrFail` if generation did not complete), then sleeps until the export's expiry and runs `expire`. | Activities retry (5 attempts). `recoverOrFail` resolves an interrupted job instead of leaving it half done, and `expire` repeats every 5 seconds until it reports complete. |
| Payments (payments overlay only) | `PaymentWorkflow` (payments-worker) | Loops `advance(paymentId)` every 5 seconds until the payment is terminal: screening, reserve funds, send the clearing instruction through the MQ outbox, interpret clearing replies. | See "Payments compensation" below. |
| AI chat/agents | `ai-banking` | Agent workflows call guardrails and read-only banking tools. | No writes to the ledger; there is nothing to compensate. |

### Payments compensation

`PaymentSteps.process` is a state machine over `payments.payment`. Each step is idempotent and runs under a row lock:

1. Screening. A denied payment moves to `REJECTED`. The audit reason is `SCREENING_DENIED`, and when fraud sent a reason it is appended (`SCREENING_DENIED: …`). Nothing has been reserved.
2. Reserve. The accounts service places a hold (`Movement.RESERVE`). A refused hold moves the payment to `REJECTED` (`RESERVATION_DENIED`). On success the instruction is written to `payments.outbox` in the same transaction.
3. Clearing replies. `SETTLED` calls `Movement.COMMIT`, which posts the debit and releases the hold. `REJECTED` calls `Movement.COMPENSATE`, which releases the hold with no posting. A settlement counts only when it matches the reconciliation result for its business date.
4. Doubt goes to a human. Contradictory or mismatched evidence, or no reply before `PAYMENTS_REPLY_TIMEOUT`, moves the payment to `REVIEW_REQUIRED` and keeps the hold. An operator records a decision against a specific evidence ID, and the workflow applies it. Late conflicting replies are flagged for investigation instead of overwriting the outcome.

`complete` throws when the ledger does not acknowledge the commit or compensation, so Temporal retries the activity until the accounts service confirms. See [money-movement-recovery.md](money-movement-recovery.md) for the recovery gates.

## The ledger reservation protocol (movements and payments)

Customer movements, legacy transactions and payments all use the same three actions against `accounts-service`, defined in `MovementReservations` (`RESERVE`, `COMMIT`, `COMPENSATE`) and mirrored in transactions-service by `MovementCoordinator.Action`.

Each operation has a UUID and a row in `accounts_service.movement_reservations` with a state:

- `RESERVE` checks ownership, currency match, active status and `balance - held >= amount`, then inserts a `RESERVED` row. The hold reduces available funds immediately, but the balance does not change yet.
- `COMMIT` moves a `RESERVED` row to `COMMITTED` and writes the postings to the account journal.
- `COMPENSATE` moves a `RESERVED` row to `COMPENSATED` and releases the hold. If no reservation exists yet, it inserts a `COMPENSATED` tombstone, so a delayed `RESERVE` that arrives afterwards cannot take a hold.
- Repeating an action in its final state is a no-op. Reusing an operation ID with a different amount, accounts or currency is rejected with a conflict.

### Customer movements (`/api/v1/movements`)

`CustomerMovements` (transactions-service) records each movement in `transactions_service.customer_movements`, keyed by the caller's `Idempotency-Key`, with a `stage` and a `next_attempt` time. This is the producer of `movement-lifecycle-v1`. A scheduled worker (`transactions.movements.delay-ms`, default 500 ms) claims one due row at a time with `FOR UPDATE SKIP LOCKED` and advances it, so several replicas can run it safely:

1. `SCREENING`: fraud check, then (for transfers) the compliance check. A rejection moves the movement to `REJECTED` (`SCREENING_REJECTED`). If fraud or compliance is unavailable, the row stays in `SCREENING` with reason `SCREENING_UNAVAILABLE` and is retried after 30 seconds. This path does not fail open: the `fraud.fail-open` setting only changes what the fraud client reports, and an "unavailable" answer is treated as unresolved either way.
2. `RESERVE`: `applyExact(RESERVE)` on the ledger, with the movement ID as the operation ID. Not found, inactive account, currency mismatch, insufficient funds and other definite refusals (`PERMISSION_DENIED`, `INVALID_ARGUMENT`, an `ABORTED` the ledger repeats on retry) move the movement to `REJECTED` with a reason code and give the limit charge back. Any other ledger error keeps the stage and retries with exponential backoff from 15 seconds (`LEDGER_UNRESOLVED`).
3. `POST`: `applyExact(COMMIT)`. On success the worker writes the `transactions` row (`ON CONFLICT (movement_id) DO NOTHING`), ensures the legacy `transaction-events` outbox row exists, enqueues the lifecycle event and marks the movement `POSTED`. A ledger error retries with backoff; a definite refusal moves the movement to `REVIEW_REQUIRED`, because its reservation may still be held.
4. `REVIEW_REQUIRED`: the worker stops after `transactions.movements.max-attempts` unresolved or failed attempts in one stage, or a failure past `transactions.movements.max-age`. An operator either resumes it or sets `COMPENSATE`, in which the worker releases the reservation and limit charge and rejects the movement (`OPERATOR_COMPENSATED`). See `money-movement-recovery.md`.

A movement that is rejected before `RESERVE` holds nothing, so there is nothing to release. `CustomerMovements` calls `COMPENSATE` only for an operator-requested `COMPENSATE` stage. Retries are safe because every ledger call repeats the same operation ID and `MovementReservations` treats a repeated action in its final state as a no-op. The lifecycle `eventId` is deterministic (`UUID.nameUUIDFromBytes("<movementId>:<status>")`), so a replayed transition produces the same ID and consumers can deduplicate. The `transactions.movements.oldest.pending.seconds` gauge shows the age of the oldest unfinished movement.

### Legacy transactions (`/transactions`)

`TransactionService` still uses `MovementCoordinator.execute`, which adds a durable decision row (`transactions_service.movement_decisions`) with states `STARTED`, `READY_TO_POST`, then `COMMITTED` or `ABORTED`, plus a `finalized` flag:

1. Insert the decision as `STARTED` in its own transaction.
2. In a second transaction: reserve on the ledger, save the transaction as `PENDING`, move the decision to `READY_TO_POST`.
3. `resolve`: a `READY_TO_POST` decision commits on the ledger, and the same database transaction marks the transaction `COMPLETED`, enqueues the outbox event and finalizes the decision. A decision still `STARTED` is flipped to `ABORTED` and compensated.
4. If the ledger call fails or its answer is lost, the transaction is not rolled back blindly. The caller gets 503 ("outcome requires reconciliation") and the hold stays. `reconcilePendingMovements` (every 30 seconds) and the next movement touching the same accounts resolve the operation with its original ID.

`TransactionRollbackTest` pins this legacy behavior:

- `compensatesAfterLedgerFailureAndAllowsRetry`: a failure after the ledger reserve (the test saves an over-long description, so the transaction row cannot be written) produces the call order `RESERVE` then `COMPENSATE`, leaves no transaction row, and a retry then does `RESERVE` then `COMMIT` and persists exactly one completed transaction.
- `retryReconcilesCommittedDecisionAfterAmbiguousAccountResponse`: when the `COMMIT` response is lost the call returns 503 and keeps the transaction; the next movement re-sends `COMMIT` for the first operation ID, and both transactions end up recorded.
- `cancellationIsOwnedConditionalAndIdempotent`: cancelling a `PENDING` transaction works only for its owner and is idempotent.

On this legacy path, fraud screening fails open unless `FRAUD_FAIL_OPEN=false`.

## Choreography with Kafka

Services that only need to know that something happened do not take part in a workflow:

```
transactions-service ──(same DB transaction)──> event_outbox ──relay──> transaction-events
                                                                      └> movement-lifecycle-v1
payments-worker ───────────────────────────────> payments.outbox ─────> payment-events.v1
                                                                          │
                              notification-service (consumer group) <─────┘
                              ClickHouse analytics (optional overlay)  <──┘
```

- The producer writes the event to an outbox table in the same database transaction as the state change, so an event exists if and only if the state change committed. A relay publishes it afterwards. The transactions relay leases one row at a time, publishes outside the claim transaction, quarantines poison rows and prunes old ones.
- Delivery is at least once. Every consumer deduplicates: notification-service uses a unique transaction/status index in MongoDB, `movement-lifecycle-v1` consumers deduplicate by `eventId`, and the ClickHouse fact tables are `ReplacingMergeTree`.
- Payloads are Avro in Confluent wire format. The contracts are in `contracts/avro/`.
- notification-service persists a per-channel delivery intent before it commits the Kafka offset. Provider failures retry and then land as `EXHAUSTED`, and malformed messages go to `events_quarantine` before the offset moves on.
- There is no compensation for a published event. A consumer that fails keeps its own retry or quarantine state and never asks the producer to undo anything. If the business outcome has to be reversed, the producer emits a new event (a movement ends `REJECTED`, a payment `REJECTED`), it does not retract the earlier one.

## Choosing between them

- Use a Temporal workflow when the process needs timers, human decisions, bounded retries or compensation across more than one service, and a person will ask "where is this one stuck?".
- Use the outbox plus Kafka when the work is a reaction that the producer neither waits for nor needs to undo.
- Keep every step idempotent. Operation IDs, event IDs and unique indexes are what make retries and replays safe in both styles.
