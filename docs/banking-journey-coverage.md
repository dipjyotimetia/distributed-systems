# Banking journey coverage

This matrix tracks the frontend API contracts and their test evidence.
Bracketed catch-all route handlers expose multiple operations. The KYC and
cards rows are Next.js HTTP adapters over the Buf clients generated from
`contracts/proto/kyc/kyc.proto` and `contracts/proto/cards/cards.proto`.

| Method and frontend route | Expected outcome | Test layer | Evidence |
| --- | --- | --- | --- |
| GET `/api/v1/openbanking/recipients`, GET and POST `/api/v1/openbanking/consents`, POST `/api/v1/openbanking/consents/[id]/revoke`, GET `/api/v1/openbanking/consents/[id]/data-access` | Customer chooses a recipient, shares, sees what was read and stops sharing on `/data-sharing` | Service, frontend unit, real stack | `internal/httpapi` tests in `backend/openbanking-service` and `DataSharing.test.tsx` (consent lifecycle, scope and account enforcement, revoked and expired denial, envelope and pagination) and `TestPostgresEndToEnd` against Postgres; Java `OpenBankingInternalTokensTest` for the accounts and transactions allowlists. The simulator's `data-sharing` journey registers, consents, reads as the recipient, and is refused after revocation. Recipient endpoints under `/cds-au/**` are not browser routes |
| GET `/api/v1/accounts` | Owned accounts, an array by default and a page on request | Temporal, service integration | `LedgerJourney.VerifyAccounts` verifies the owned array and page metadata |
| POST `/api/v1/accounts` | Create an account with the requested balance and currency | Temporal, service integration | `Journey.CreateAccount` and `AccountServiceIntegrationTest` |
| GET `/api/v1/accounts/[id]` | Return an owned account | Temporal | `LedgerJourney.VerifyAccounts` compares the detail and checks an empty cross-user 404 |
| PUT `/api/v1/accounts/[id]` | Update account type or status | Temporal, service integration | `VerifyAccountTypeUpdate` and `updateAccountTypePreservesBalanceAndOwnership` cover type changes; status uses the same lifecycle rules as PATCH |
| DELETE `/api/v1/accounts/[id]` | Close an owned zero-balance account, return 204 on repeat | Real stack, service integration | `VerifyAccountLifecycle` checks repeated closure and retained history. `MovementReservationsPostgresTest` races closure against an incoming movement |
| PATCH `/api/v1/accounts/[id]/status` | Freeze, unfreeze, or close subject to lifecycle rules | Real stack, service integration | `VerifyAccountLifecycle` and `MovementReservationsPostgresTest` check freeze, unfreeze, and movement rejection |
| GET `/api/v1/accounts/[id]/balance` | Return the owned balance and currency | Temporal, service integration | `Journey.Verify` checks exact balances and `LedgerJourney.VerifyFinancialEnrichment` checks provider requests |
| POST `/api/v1/accounts/[id]/export-statement` | Generate an inline or stored statement | Temporal | `LedgerJourney.VerifyAccounts` verifies inline JSON and `StatementJourney.VerifyStoredStatement` reads back the S3-compatible object |
| GET `/api/v1/accounts/[id]/transactions` | Return the ledger after an account ownership check | Temporal, service integration | `LedgerJourney.VerifyLedger` checks ordered rows and a cross-user 404 |
| GET `/api/v1/accounts/[id]/transactions/summary` | Return counts after an account ownership check | Temporal, service integration | `LedgerJourney.VerifyLedger` checks counts and a cross-user 404 |
| GET `/api/v1/accounts/search` | Page matching owned accounts | Temporal, service integration | `LedgerJourney.VerifyAccounts` verifies a filtered page and ownership |
| POST `/api/v1/accounts/credit-cards`, GET `/api/v1/accounts/[id]/credit-card` | Apply for a credit card and get a decision, then see what is owed, the last statement, interest and purchases, and repay | Service integration, frontend unit, real stack | `CreditCardTest` runs a card from application to its second statement (limit, holds, refusal of transfers out, interest, late fee, reconciliation), `CreditAssessmentTest`, `GeneralLedgerPostgresTest`, `CreditCardPanel.test.tsx` and `credit-card.test.tsx`. The simulator's `credit-card` journey applies, buys with the card and repays it |
| GET `/api/v1/accounts/summary` | Count owned accounts by type and active status and sum balances | Temporal, service integration | `LedgerJourney.VerifyAccounts` verifies scoped count, type and exact balance |
| GET `/api/v1/ai/chat` | Discover available providers | Temporal | `AIJourney.VerifyAIProviders` checks discovery of all five providers |
| POST `/api/v1/ai/chat` | Aggregate five providers, preserve locale, and handle provider failures | Temporal | `AIJourney.VerifyAIChat` checks locale, five successes, one failure and five failures against fixture responses |
| POST `/api/v1/ai/chat` (`mode=agent`) | Durable Temporal banking agent with read-only tools and guardrails | Unit, real stack | `backend/ai-service/tests/test_workflows_fixture.py` covers happy path and blocked transfer tools. The simulator's `assistant` and `agent-payment` journeys run the agent and a confirmed and a declined payment |
| POST `/api/v1/disputes/research` (ai-service) | Single-pass dispute research draft (case context + policy RAG) persisted via internal disputes API | Unit, real stack | `test_dispute_research_workflow_saves_structured_draft` and the simulator's `dispute-review` journey |
| GET `/api/v1/healthz` | Return frontend health | Temporal startup | `testJourney` checks HTTP 200 from Next.js |
| GET `/api/v1/transactions` | Return the owned ledger, with optional filters and paging | Temporal, service integration | `LedgerJourney.VerifyLedger` checks the full list and a filtered page |
| POST `/api/v1/transactions` | Dispatch a supported generic transaction to its operation | Temporal | `LedgerJourney.MoveFunds` dispatches a deposit and verifies the resulting ledger |
| GET `/api/v1/transactions/[id]` | Read an owned transaction | Temporal, service integration | `LedgerJourney.VerifyLedger` compares exact detail and checks a cross-user 404 |
| PATCH `/api/v1/transactions/[id]/cancel` | Cancel an owned pending record once, return 409 for settled records | Temporal, service integration | `LedgerJourney` checks settled conflict, pending cancellation, retry and foreign ownership through Next.js and PostgreSQL |
| POST `/api/v1/transactions/create` | Dispatch a supported generic transaction to its operation | Temporal | `LedgerJourney.MoveFunds` dispatches a withdrawal and verifies the resulting ledger |
| POST `/api/v1/transactions/deposit` | Complete a deposit and update the ledger | Temporal, service integration | `LedgerJourney.MoveFunds` checks the completed deposit and exact ledger amount |
| POST `/api/v1/transactions/withdraw` | Complete a withdrawal or reject insufficient funds | Temporal, service integration | `LedgerJourney.MoveFunds` checks the withdrawal. `RejectWithdrawal` checks insufficient funds |
| POST `/api/v1/transactions/transfer` | Settle the transfer once and return 400 with `INSUFFICIENT_FUNDS` for a subsequent rejected transfer | Temporal | `Journey.SubmitTransfer`, `Journey.Verify`, and `Journey.Reject` check the completed transfer and rejected attempts |
| POST `/api/v1/transactions/payees/name-check` | Say whether a name fits an account at this bank, showing the real name only for a close match | Service integration, frontend unit | `NameMatchTest`, `PayeePaymentsIntegrationTest`, `CustomerLookupTokensTests` and `PaymentsHub.test.tsx` |
| GET and POST `/api/v1/transactions/scheduled-payments`, DELETE `/api/v1/transactions/scheduled-payments/[id]` | Schedule a one-off or repeating payment, list what happened to it and cancel it | Service integration, frontend unit, real stack | `PayeePaymentsIntegrationTest` covers payment once per date, refusal, unknown outcome and cancellation; `PaymentsHub.test.tsx` covers the form and list. The simulator's `scheduled-payments` journey cancels a plan and waits for the bank to make a payment dated today |
| GET `/api/v1/transactions/recent` | Return the newest owned ledger entries | Temporal, service integration | `LedgerJourney.VerifyLedger` verifies newest-first returned entries |
| GET `/api/v1/transactions/search` | Page matching owned ledger entries | Temporal, service integration | `LedgerJourney.VerifyLedger` checks a filtered deposit page |
| GET `/api/v1/transactions/summary` | Count owned ledger entries by type and status | Temporal, service integration | `LedgerJourney.VerifyLedger` checks totals by type and completed status |
| GET `/api/v1/users/check-email` | Return email availability | Temporal | `IdentityJourney.AssertAvailability` checks availability before and after registration |
| GET `/api/v1/users/check-username` | Return username availability | Temporal | `IdentityJourney.AssertAvailability` checks availability before and after registration |
| POST `/api/v1/users/login` | Authenticate valid credentials and reject invalid credentials | Temporal, Playwright | `IdentityJourney` checks accepted and rejected credentials. `real-backend.spec.ts` checks cookie-backed login |
| GET `/api/v1/users/profile` | Return the authenticated profile | Temporal, Playwright | `IdentityJourney.AssertLoginAndProfile` verifies different identities and `real-backend.spec.ts` verifies session restoration |
| POST `/api/v1/users/register` | Register synthetic identity and reject duplicates | Temporal | `IdentityJourney.Register` and `AssertIdentityConflicts` check registration and conflicts on username and email |
| POST `/api/v1/users/logout` | Clear the browser session cookie | Playwright | `real-backend.spec.ts` checks logout |
| GET and POST `/api/v1/disputes/[[...casePath]]` | File, read and withdraw owned disputes and respond to evidence requests | Playwright and integration | `disputes.real-backend.spec.ts`, the disputes scenario, and the simulator's `disputes` journey for withdrawal |
| POST `/api/v1/kyc` | Store a KYC application and return the pending case | Service, Temporal | `kyc-service` store and workflow tests. `KYCCardsJourney.ApplyKYC` applies with `REVIEW` and `REJECT` references through the frontend |
| GET `/api/v1/kyc` | Return the customer's latest KYC status | Service, Temporal | `GetStatus` is gated by the same JWT as Apply. `AwaitKYCStatus` waits for APPROVED and REJECTED and `AssertKYCPending` checks a waiting case |
| GET and POST `/api/v1/operations/kyc` | List review cases (including proposals awaiting a second operator, with proposer and time) and record an operator decision, approve, reject or withdraw | Service, Temporal | `Queue` and `Decide` require `KYC_OPERATOR_IDS`; the page is `/operations/kyc`. `AssertKYCOperator`, `DecideKYC` and `AssertDecideConflict` check the operator and customer roles, approval and FailedPrecondition on a decided case. `AssertKYCWaiting` covers a worker outage and `AssertKYCNeedsSecondOperator` a high-risk case that needs two operators |
| POST `/api/v1/cards` | Issue a virtual card after KYC approval | Service, Temporal | `TestIssueRequiresKycAndAuthorizeIsIdempotent`. `AssertCardRequiresKYC`, `IssueCard` and `AssertCardOnForeignAccount` check PermissionDenied before approval and for a foreign account |
| POST `/api/v1/cards/authorize` | Authorize a purchase once for an idempotency key | Service, Temporal | The same cards test covers replay and `DECLINE`. `AuthorizeCard` and `AssertAuthorizationReplay` check the approval, the replay, a conflicting reuse and the ledger balance |
| GET and POST `/api/v1/operations/disputes/[[...casePath]]` | List disputes, request evidence, and resolve cases for allowlisted operators | Playwright and integration | `disputes.real-backend.spec.ts` and the disputes scenario. The simulator's `dispute-review` journey refuses and then approves a resolution as the second operator |
| GET and POST `/api/v1/accounts/[id]/statement-jobs/[[...jobPath]]` | Queue an export, inspect job state, and download it before expiry | Integration | Statement jobs and worker recovery in the [integration guide](../tests/integration/README.md#disputes-and-statement-worker-recovery) |
| GET `/api/v2/accounts/[id]/balances` and GET and POST `/api/v2/accounts/[id]/statement-jobs/[[...]]` | Queue a period statement, poll it to READY, download it as JSON or PDF (`/document`) only as its owner, and recover after a worker outage | Temporal, unit | `StatementPdfTest`, `AccountHoldersTest`, `ExactAccountsControllerTest` and `StatementJobJourney` in the [integration guide](../tests/integration/README.md#statement-jobs-and-kyc-cards-scenarios) |
| GET and POST `/api/v1/knowledge/[[...path]]` | List/upload documents, search seeded policies, download content/excerpts for RAG | Service unit | `backend/knowledge-service/tests/test_api.py` covers seed/search/upload ACL; official MCP SDK server in `test_mcp.py` (`mcp` / `MCPServer`) |
| POST `/api/v1/ai/chat` (`mode=agent` + knowledge tools) | Agent may call `search_knowledge` / `get_document_excerpt` | Unit | Fixture heuristic in `temporal/llm.py`; allow-list in `temporal/guardrails.py` |
| Dispute research policy path | Research workflow retrieves policy corpus before drafting | Unit | `test_dispute_research_workflow_saves_structured_draft` registers `execute_tool` / `search_knowledge` |

## Shared deployment checks

The same smoke script runs through the frontend in the Compose disputes
scenario and the Kubernetes journey overlay. Both use the integration
suite’s synthetic providers.

| Journey | Assertion in both environments |
| --- | --- |
| Identity | Register, sign in and verify the new customer has no accounts |
| Transfer | Move 10 between owned accounts and verify the source balance in the exported statement |
| Notification | Deposit funds and poll until the notification consumer returns the matching completed event |
| Dispute | File against the completed transfer and read the open case |
| Statement | Queue an export and download the owned statement after the worker marks it ready |

The Compose browser tests also replace workers during dispute and statement
processing. The Kubernetes smoke additionally checks the W3C trace in Jaeger.

## Cross-service boundaries

| Boundary | Expected outcome | Test layer | Evidence |
| --- | --- | --- | --- |
| Temporal worker replacement | The replacement worker completes the original run after the signal | Temporal | `TestBankingIntegration` reads the completion event and its worker identity |
| Fraud and compliance | Correct screening calls, and denial or provider failures leave the ledger untouched | Temporal, real Go service | `AssertFraudRejections` checks rule denial and provider failure. Separate read activities verify the three providers, balances and ledger |
| Movement reservations | PostgreSQL serializes competing movements and closure; a durable ledger decision controls settlement or compensation | PostgreSQL service integration | `MovementReservationsPostgresTest` checks row locks, signed account commands and rollback. `TransactionRollbackTest` checks compensation and reconciliation |
| Payments | Local stubs receive the expected payment fan-out | Temporal | `LedgerJourney.VerifyPayments` checks correlated Stripe, PayPal and ComplyAdvantage requests |
| Broker and notification providers | One matching event and one request to each notification provider | Temporal | `Journey.VerifyKafka` reads Kafka independently and `VerifyDeliveries` checks each provider’s request and status |
| MongoDB and consumer recovery | Persist the event and handle restart, duplicates, and provider failures | Temporal recovery | `VerifyMongo` queries the database. `RecoveryJourney` checks offsets, restarts, duplicate delivery and an HTTP 503 |
| Kubernetes, trace propagation, and traffic replay | Smoke and trace checks pass, and offline WireMock replay succeeds | Scheduled and manual CI | `kubernetes-smoke.py` checks the deployed frontend and Jaeger trace. The replay job runs `make replay-gate` |

## ActiveMQ Artemis development components

The optional Compose overlay provisions the Artemis broker and the
clearing simulator with its own PostgreSQL database. Configure
`BANKING_MQ_APP_PASSWORD` and
`BANKING_CLEARING_DB_PASSWORD` through the deployment environment.

```sh
docker compose -f docker-compose.yml -f docker-compose.mq.yml up -d clearing-simulator
```

The default broker image is `apache/activemq-artemis:2.44.0-alpine` for amd64 and ARM64. MQ and both databases stay on the Compose
network.

| Queue | Purpose |
| --- | --- |
| `DEV.QUEUE.PAYMENTS.REQUEST` | Persistent outbound instructions |
| `DEV.QUEUE.PAYMENTS.REPLY` | Persistent clearing acceptance, rejection and settlement records |
| `DEV.QUEUE.PAYMENTS.BACKOUT` | Invalid messages rolled back three times |

The simulator uses a durable clearing reference per payment ID. It sends
a single logical acceptance and delayed settlement for a normal destination.
The synthetic destinations `REJECT000001` and `SILENT000001` exercise
definitive rejection and a missing reply. The payments worker calls the existing fraud and account services, checks
the configured compliance endpoint, and keeps ambiguous outcomes in review.
The full Compose payment journey also needs the payments overlay and
`BANKING_PAYMENTS_DB_PASSWORD`, `BANKING_PAYMENTS_JWT_SECRET`,
`BANKING_PAYMENTS_MOVEMENT_SECRET`, `BANKING_PAYMENTS_COMPLIANCE_URL`,
and `BANKING_PAYMENTS_COMPLIANCE_TOKEN`.

```sh
docker compose -f docker-compose.yml -f docker-compose.mq.yml -f docker-compose.payments.yml up -d
```

Use an AUD source account and open `/payments/clearing`. The worker publishes
lifecycle events to `payment-events.v1`. The focused component checks cover PostgreSQL holds, Temporal worker
replacement, Kafka acknowledgement replay, S3-compatible upload retries,
and reconciliation. The full browser-to-clearing run and recovery checks
against the pinned Artemis image are pending in both Compose and Kind.
An external Artemis deployment also requires runtime verification.

### Settlement files and operator queue

Provide a private bucket through `BANKING_SETTLEMENT_BUCKET`. Set
`BANKING_SETTLEMENT_S3_ENDPOINT` for an S3-compatible service. The clearing
simulator needs object write and read access to check whether an upload retry matches the existing object. The reconciliation job needs object
read access under `settlement/aud/`. Configure separate credentials with the
`BANKING_SETTLEMENT_WRITER_*` and `BANKING_SETTLEMENT_READER_*` variables, or
provide credentials through the runtime. The cutoff defaults to 17:00
Sydney time. Set `BANKING_SETTLEMENT_CUTOFF` to change it for both components.

```sh
docker compose -f docker-compose.yml -f docker-compose.mq.yml -f docker-compose.payments.yml \
  run --rm payments-reconciliation
```

The MQ settlement reply carries the clearing business date as message metadata. Reconciliation uses that date even when network delays move the booking past the cutoff. The job processes closed dates. Set `BANKING_SETTLEMENT_BUSINESS_DATE` to
replay a specific date. Set `BANKING_SETTLEMENT_FIRST_DATE` to start a new deployment from a known earlier business date. An identical file is idempotent. A changed file
for an already processed date fails and preserves the original evidence.
Optional ISO 20022 intake (`pain.001`), clearing instructions (`pacs.008`) and camt.053 reconciliation over SFTP are in
[iso20022-and-file-exchange.md](iso20022-and-file-exchange.md).
The read-only queue is available at
`GET /api/v1/operations/payments/reconciliation` to customers whose IDs are
listed in `BANKING_PAYMENTS_OPERATOR_IDS`. Operators can open the same queue at `/operations/payments`.
Payments with contradictory clearing evidence wait there for a decision; `payment-recovery.py` resolves one each way.
