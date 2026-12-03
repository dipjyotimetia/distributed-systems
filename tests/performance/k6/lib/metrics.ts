// Custom metrics. They must be created in the init context, so they live in one module.
import { Counter, Trend } from 'k6/metrics';

/** Accept (202) to a terminal movement status as seen by polling GET /api/v1/movements/{id}. */
export const movementPostedMs = new Trend('movement_posted_ms', true);
/** One sample per movement that reached a terminal state, tagged status and reason. */
export const movementOutcomes = new Counter('movement_outcomes');
/** Movements still PENDING when polling gave up: the posting worker is behind. */
export const movementPollTimeouts = new Counter('movement_poll_timeouts');
/** Any 429 from the gateway: the run measured throttling instead of capacity. */
export const rateLimited = new Counter('rate_limited_responses');
/** Idempotent replays that returned the original movement id. */
export const replaysConfirmed = new Counter('idempotent_replays_confirmed');
/** Teardown reconciliation failures (ledger invariants, Prometheus backlog). Must stay 0. */
export const correctnessViolations = new Counter('correctness_violations');

/** POST statement-job to status READY. Measures the Temporal statementExportV1 workflow. */
export const statementJobReadyMs = new Trend('statement_job_ready_ms', true);
export const statementJobsReady = new Counter('statement_jobs_ready');
export const statementJobsFailed = new Counter('statement_jobs_failed');
