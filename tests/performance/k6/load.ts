// Load: an open-model ramping-arrival-rate with a fixed traffic mix.
//
//   60% reads | 30% transfer movements | 10% idempotent replays   (see lib/mix.ts)
//
// Arrival-rate means k6 starts iterations at the target rate regardless of how slowly the
// system answers, so latency growth shows up as latency, not as quietly reduced traffic. If
// k6 runs out of VUs it records dropped_iterations instead, and that fails the run.
//
// Users: each iteration picks user (iterationInTest mod USERS). With USERS >= MAX_VUS no user
// has more than one iteration in flight, and requests spread evenly, so per-user traffic stays
// far below the gateway limit of 10 req/s (burst 20). Any 429 fails the run.
import exec from 'k6/execution';
import { config } from './lib/config.ts';
import { provisionUsers, type Fixtures } from './lib/fixtures.ts';
import { mixedIteration } from './lib/mix.ts';
import { verifyCorrectness } from './lib/reconcile.ts';
import { commonThresholds, merge, movementThresholds } from './lib/thresholds.ts';

const users = config.users || Math.max(40, config.maxVus);

export const options = {
  scenarios: {
    load: {
      executor: 'ramping-arrival-rate',
      startRate: 1,
      timeUnit: '1s',
      preAllocatedVUs: config.preAllocatedVus,
      maxVUs: config.maxVus,
      stages: [
        { target: config.rate, duration: config.rampUp },
        { target: config.rate, duration: config.hold },
        { target: 0, duration: config.rampDown },
      ],
      gracefulStop: '30s',
    },
  },
  thresholds: merge(commonThresholds(), movementThresholds(), {
    // The generator or the system could not keep up with the arrival rate. Starting value.
    dropped_iterations: ['count<10'],
  }),
  setupTimeout: '10m',
  teardownTimeout: '10m',
};

export function setup(): Fixtures {
  if (users < config.maxVus) {
    console.warn(`USERS (${users}) < MAX_VUS (${config.maxVus}): one user may serve concurrent iterations and trip the rate limiter`);
  }
  return provisionUsers(users);
}

export default function (data: Fixtures): void {
  mixedIteration(data.users[exec.scenario.iterationInTest % data.users.length]);
}

export function teardown(data: Fixtures): void {
  // Movements here are transfers between a user's own two accounts, so total == seed.
  verifyCorrectness(data, { conserved: true });
}
