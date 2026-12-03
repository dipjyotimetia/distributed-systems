// Stress: step the arrival rate up (STEP_RATES, default 10,20,30,45,60,80 iterations/s, each
// held for STEP_SECONDS) with the load.ts mix, to find where the system bends or breaks.
//
// What "breaks" means here, in the order it usually happens:
//   1. movement_posted_ms grows: the single movement-posting worker is the bottleneck
//      (about 20 steps per 0.5 s tick, three steps per movement), so submits stay fast (202 is
//      durable) while movements queue.
//   2. movement_poll_timeouts rises and transactions_movements_oldest_pending_seconds climbs.
//   3. dropped_iterations appears: k6 ran out of VUs because iterations got slow.
//   4. read latency and http_req_failed degrade as the gateway or services saturate.
//
// Every request is tagged with its step, and each step has an always-passing threshold so k6
// reports per-step sub-metrics in the summary and in results/stress-summary.json. Read those to
// find the first step that crosses the limits in lib/config.ts. The pass/fail thresholds below
// are deliberately loose: stress is expected to find a limit, but money must still be correct.
import exec from 'k6/execution';
import { config } from './lib/config.ts';
import { provisionUsers, type Fixtures } from './lib/fixtures.ts';
import { mixedIteration } from './lib/mix.ts';
import { verifyCorrectness } from './lib/reconcile.ts';
import { commonThresholds, merge, type Thresholds } from './lib/thresholds.ts';

const RAMP_SECONDS = Math.min(10, Math.floor(config.stepSeconds / 2));
const users = config.users || Math.max(120, config.maxVus);
const maxVus = Math.max(config.maxVus, users); // one user per possible VU
const steps = config.stepRates;

const stages = steps.flatMap((target) => [
  { target, duration: `${RAMP_SECONDS}s` },
  { target, duration: `${config.stepSeconds - RAMP_SECONDS}s` },
]);

/** Sub-metric per step. `max>=0` always holds; it only makes k6 emit the step's numbers. */
function perStep(): Thresholds {
  const sets: Thresholds = {};
  steps.forEach((_, step) => {
    sets[`http_req_duration{op:read,step:${step}}`] = ['p(95)>=0'];
    sets[`http_req_duration{op:movement_submit,step:${step}}`] = ['p(95)>=0'];
    sets[`http_req_failed{step:${step}}`] = ['rate>=0'];
    sets[`movement_posted_ms{step:${step}}`] = ['p(95)>=0'];
    sets[`movement_poll_timeouts{step:${step}}`] = ['count>=0'];
  });
  return sets;
}

export const options = {
  scenarios: {
    stress: {
      executor: 'ramping-arrival-rate',
      startRate: 1,
      timeUnit: '1s',
      preAllocatedVUs: Math.min(config.preAllocatedVus * 2, maxVus),
      maxVUs: maxVus,
      stages: [...stages, { target: 0, duration: config.rampDown }],
      gracefulStop: '60s',
    },
  },
  thresholds: merge(
    commonThresholds(),
    {
      // Loose on purpose (starting values): failing here means the system fell over, not that it bent.
      http_req_failed: [
        'rate<0.10',
        { threshold: 'rate<0.50', abortOnFail: true, delayAbortEval: '30s' }, // dead: stop hammering it
      ],
      checks: ['rate>0.90'],
      'http_req_duration{op:read}': ['p(95)<2000'],
      'http_req_duration{op:movement_submit}': ['p(95)<3000'],
    },
    perStep(),
  ),
  setupTimeout: '15m',
  teardownTimeout: '30m',
};

const STEP_MS = config.stepSeconds * 1000;

export function setup(): Fixtures {
  return provisionUsers(users);
}

export default function (data: Fixtures): void {
  const elapsed = Date.now() - exec.scenario.startTime;
  const step = Math.min(Math.floor(elapsed / STEP_MS), steps.length - 1);
  exec.vu.tags['step'] = String(step);
  mixedIteration(data.users[exec.scenario.iterationInTest % data.users.length]);
}

export function teardown(data: Fixtures): void {
  // The point of running this after overload: a saturated system must still be correct, and
  // the backlog must drain. The drain budget is long because stress can queue thousands of movements.
  verifyCorrectness(data, { conserved: true, drainSeconds: Math.max(config.drainTimeoutSeconds, 600) });
}
