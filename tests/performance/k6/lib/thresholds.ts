// Shared thresholds. THE LATENCY LIMITS ARE STARTING VALUES TO CALIBRATE: they are guesses
// chosen to be demanding but plausible for the Compose stack, not measured SLOs. Run the
// scenarios on your target hardware, then set READ_P95_MS, SUBMIT_P95_MS and friends (or edit
// lib/config.ts) once you know what "normal" is.
import { config } from './config.ts';

export type Thresholds = Record<string, Array<string | { threshold: string; abortOnFail: boolean; delayAbortEval?: string }>>;

/** Gates common to every scenario that moves money. */
export function commonThresholds(): Thresholds {
  return {
    // Intended 4xx (idempotency 409s, 404/401/400 contract probes) are declared per request
    // with expectedStatuses, so this counts only genuine failures, 429s and 5xx included.
    http_req_failed: ['rate<0.01'],
    checks: ['rate>0.99'],
    // The gateway throttles at 10 req/s per user. Any 429 means the run measured the rate
    // limiter instead of the system: add users (USERS) or lower the rate.
    rate_limited_responses: ['count==0'],
    // Teardown reconciliation and Prometheus backlog assertions.
    correctness_violations: ['count==0'],
  };
}

export function movementThresholds(): Thresholds {
  return {
    [`http_req_duration{op:read}`]: [`p(95)<${config.readP95Ms}`],
    [`http_req_duration{op:movement_submit}`]: [`p(95)<${config.submitP95Ms}`],
    [`http_req_duration{op:movement_replay}`]: [`p(95)<${config.submitP95Ms}`],
    // Accept -> POSTED. Bounded by the single posting worker (about 20 steps per 0.5 s tick,
    // three steps per movement), so this is the metric that bends first as load rises.
    movement_posted_ms: [`p(95)<${config.postedP95Ms}`],
  };
}

export function merge(...sets: Thresholds[]): Thresholds {
  return Object.assign({}, ...sets);
}
