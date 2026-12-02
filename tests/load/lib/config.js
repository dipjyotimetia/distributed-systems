// Shared configuration for the k6 load tests. Everything is driven by environment
// variables so the same scripts run against Compose (gateway :8080), the Next.js
// frontend (:3000, which proxies /api/v1/* to the gateway) or a Kubernetes
// port-forward.

export const BASE_URL = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/+$/, '');
export const PROFILE = (__ENV.PROFILE || 'smoke').toLowerCase();
export const PASSWORD = __ENV.LOAD_USER_PASSWORD || 'LoadTest123!';
export const USER_POOL = parseInt(__ENV.LOAD_USERS || (PROFILE === 'smoke' ? '3' : '20'), 10);
export const INITIAL_BALANCE = parseInt(__ENV.LOAD_INITIAL_BALANCE || '1000', 10);
export const TRANSFER_AMOUNT = 1;
export const MOVEMENT_CURRENCY = __ENV.LOAD_MOVEMENT_CURRENCY || 'USD';

// The gateway rate-limits per client IP, with a tighter bucket on the authentication
// endpoints (register and login). The load generator is one client IP, so it paces
// itself: setup sleeps between calls, the login scenario defaults to at most 2 requests
// per second, and 429 responses are retried after Retry-After and counted separately
// (the rate_limited metric), never as an error. To measure beyond these limits raise the
// gateway's rate-limit settings for the run (see docs/load-testing.md).
export const SETUP_PAUSE_SECONDS = parseFloat(__ENV.LOAD_SETUP_PAUSE || '0.6');
export const MAX_RATE_LIMIT_RETRIES = parseInt(__ENV.LOAD_RATE_LIMIT_RETRIES || '10', 10);
// Access tokens are short lived (15 minutes); refresh well before that.
export const TOKEN_TTL_MS = parseInt(__ENV.LOAD_TOKEN_TTL_MS || '600000', 10);
const LOGIN_RPS = parseFloat(__ENV.LOAD_LOGIN_RPS || '2');

// Service level objectives the run must satisfy. They mirror docs/slos.md; the
// thresholds are deliberately a little looser than the production SLOs because a
// single-node Compose stack shares one CPU budget with the generator.
export const SLO = {
  loginP95: parseInt(__ENV.SLO_LOGIN_P95_MS || '1500', 10),
  readP95: parseInt(__ENV.SLO_READ_P95_MS || '500', 10),
  transferP95: parseInt(__ENV.SLO_TRANSFER_P95_MS || '1500', 10),
  statementP95: parseInt(__ENV.SLO_STATEMENT_P95_MS || '5000', 10),
  errorRate: parseFloat(__ENV.SLO_ERROR_RATE || '0.01'),
};

function ramp(start, peak) {
  return {
    startRate: start,
    stages: [
      { target: peak, duration: __ENV.LOAD_RAMP || '1m' },
      { target: peak, duration: __ENV.LOAD_HOLD || '5m' },
      { target: 0, duration: '30s' },
    ],
    preAllocatedVUs: 20,
    maxVUs: 100,
  };
}

// Scenario shapes per profile. Rates are iterations per second.
const PROFILES = {
  // Short sanity check for CI or a laptop: proves every journey works and the
  // thresholds are wired, at a trickle of traffic.
  smoke: {
    login: { rate: Math.min(1, LOGIN_RPS), duration: '30s', preAllocatedVUs: 2, maxVUs: 5 },
    account_read: { rate: 3, duration: '30s', preAllocatedVUs: 2, maxVUs: 5 },
    transfer: { rate: 2, duration: '30s', preAllocatedVUs: 2, maxVUs: 5 },
    movement: { rate: 1, duration: '30s', preAllocatedVUs: 2, maxVUs: 5 },
    statement_export: { rate: 1, duration: '30s', preAllocatedVUs: 1, maxVUs: 3 },
  },
  // Ramp to a sustained plateau, then ramp down.
  load: {
    login: ramp(Math.min(1, LOGIN_RPS), LOGIN_RPS),
    account_read: ramp(20, 80),
    transfer: ramp(5, 25),
    movement: ramp(2, 10),
    statement_export: ramp(1, 3),
  },
};

export function scenarios() {
  const profile = PROFILES[PROFILE];
  if (!profile) {
    throw new Error(`unknown PROFILE '${PROFILE}', expected one of ${Object.keys(PROFILES).join(', ')}`);
  }
  const out = {};
  for (const [name, shape] of Object.entries(profile)) {
    const executor = shape.stages ? 'ramping-arrival-rate' : 'constant-arrival-rate';
    out[name] = { exec: name, executor, timeUnit: '1s', ...shape };
  }
  return out;
}
