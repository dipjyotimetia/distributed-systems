// SLO journeys: one arrival-rate scenario per customer journey that docs/slos.md defines an
// objective for, with thresholds that mirror those objectives (with a margin, because a Compose
// stack shares one machine with the generator). Also the steady traffic for chaos experiments
// (docs/chaos-testing.md, kubernetes/chaos/README.md).
//
//   make perf-slo                          # PROFILE=smoke: 30 s, a trickle of every journey
//   make perf-slo PROFILE=load HOLD=10m    # ramp, hold, ramp down: SLO evidence
//
// Journeys (each its own scenario, so its rate is fixed whatever the others do):
//   login             POST /api/v1/users/login
//   account_read      GET  /api/v1/accounts/{id}
//   transfer          POST /api/v1/transactions/transfer, own accounts, fresh Idempotency-Key;
//                     every fifth accepted key is replayed and must return the same id
//   movement          POST /api/v1/movements (TRANSFER), every fifth key replayed
//   statement_export  POST /api/v1/accounts/{id}/export-statement
//
// Every transfer stays inside one customer's two accounts, so teardown can require the pair
// total to equal the seed exactly (plus the usual reconciliation and backlog checks).
import exec from 'k6/execution';
import { check } from 'k6';
import { Counter, Rate } from 'k6/metrics';
import { config, fromCents, num, str } from './lib/config.ts';
import { provisionUsers, relogin, type Fixtures, type PerfUser } from './lib/fixtures.ts';
import { get, json, post, type Res } from './lib/http.ts';
import { replay, submitMovement, transfer } from './lib/movements.ts';
import { verifyCorrectness } from './lib/reconcile.ts';
import { commonThresholds, merge, type Thresholds } from './lib/thresholds.ts';

const PROFILE = str('PROFILE', 'smoke').toLowerCase();
if (PROFILE !== 'smoke' && PROFILE !== 'load') throw new Error(`PROFILE must be smoke or load, got "${PROFILE}"`);
const USERS = config.users || (PROFILE === 'smoke' ? 3 : 40);
const TRANSFER_CENTS = 100;
// Access tokens live 15 minutes. Each VU re-logs in a user after this long, or on any 401.
const TOKEN_TTL_MS = num('TOKEN_TTL_MS', 600000);

// SLO thresholds. Objectives and margins: docs/slos.md. Keep in step with
// scripts/slo/generate-rules.py when an objective changes.
const SLO = {
  login: num('SLO_LOGIN_P95_MS', 1500),
  account_read: num('SLO_READ_P95_MS', 500),
  transfer: num('SLO_TRANSFER_P95_MS', 1500),
  movement_submit: num('SLO_TRANSFER_P95_MS', 1500),
  statement_export: num('SLO_STATEMENT_P95_MS', 5000),
};
const ERROR_RATE = num('SLO_ERROR_RATE', 0.01);

const replayMatches = new Rate('idempotent_replay_matches');
// Insufficient funds and other business rejections are correct answers, counted apart.
const transfersRejected = new Counter('transfers_rejected_business');

type Shape = { rate: number } | { stages: Array<{ target: number; duration: string }>; startRate: number };

function ramp(peak: number): Shape {
  return {
    startRate: Math.min(1, peak),
    stages: [
      { target: peak, duration: config.rampUp },
      { target: peak, duration: config.hold },
      { target: 0, duration: config.rampDown },
    ],
  };
}

// Iterations per second. Login stays under the gateway's per-IP auth bucket (2/s), which the
// whole generator shares; the rest spread over USERS users, far below the 10/s per-user limit.
const LOGIN_RATE = num('LOGIN_RATE', 1);
const PROFILES: Record<string, Record<string, Shape>> = {
  smoke: {
    login: { rate: LOGIN_RATE },
    account_read: { rate: 3 },
    transfer: { rate: 2 },
    movement: { rate: 1 },
    statement_export: { rate: 1 },
  },
  load: {
    login: ramp(LOGIN_RATE),
    account_read: ramp(80),
    transfer: ramp(25),
    movement: ramp(10),
    statement_export: ramp(3),
  },
};

// Scenario name -> exported function (login and transfer are taken by the helpers).
const EXEC: Record<string, string> = { login: 'login_journey', transfer: 'transfer_journey' };

function scenarios() {
  const out: Record<string, unknown> = {};
  for (const [name, shape] of Object.entries(PROFILES[PROFILE])) {
    const common = { exec: EXEC[name] ?? name, timeUnit: '1s', preAllocatedVUs: PROFILE === 'smoke' ? 2 : 20, maxVUs: PROFILE === 'smoke' ? 5 : 100, gracefulStop: '30s' };
    out[name] = 'rate' in shape
      ? { executor: 'constant-arrival-rate', duration: '30s', rate: shape.rate, ...common }
      : { executor: 'ramping-arrival-rate', ...shape, ...common };
  }
  return out;
}

function sloThresholds(): Thresholds {
  const thresholds: Thresholds = {
    // Correctness: replays return the original transaction or movement.
    idempotent_replay_matches: ['rate==1'],
  };
  for (const [op, p95] of Object.entries(SLO)) {
    thresholds[`http_req_duration{op:${op}}`] = [`p(95)<${p95}`];
    thresholds[`http_req_failed{op:${op}}`] = [`rate<${ERROR_RATE}`];
  }
  return thresholds;
}

export const options = {
  scenarios: scenarios(),
  thresholds: merge(commonThresholds(), sloThresholds(), { http_req_failed: [`rate<${ERROR_RATE}`] }),
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  setupTimeout: '10m',
  teardownTimeout: '10m',
};

export function setup(): Fixtures {
  console.log(`slo profile=${PROFILE} users=${USERS}`);
  return provisionUsers(USERS);
}

function pick(data: Fixtures): PerfUser {
  return data.users[exec.scenario.iterationInTest % data.users.length];
}

// Per-VU token cache: setup's tokens expire during a long hold.
const tokens: Record<string, { token: string; at: number }> = {};
const started = Date.now();

function login(user: PerfUser, op: string): Res {
  return post('/api/v1/users/login', {
    body: { usernameOrEmail: user.username, password: config.password },
    op,
    name: 'POST /api/v1/users/login',
  });
}

function tokenFor(user: PerfUser, force = false): string {
  const hit = tokens[user.username] ?? { token: user.token, at: started };
  if (!force && Date.now() - hit.at < TOKEN_TTL_MS) return hit.token;
  const response = login(user, 'token');
  const token = response.status === 200 ? json<{ token?: string }>(response)?.token : undefined;
  if (!token) throw new Error(`re-login of ${user.username} returned ${response.status}`);
  tokens[user.username] = { token, at: Date.now() };
  return token;
}

/** Runs send(token) with a current token, once more with a fresh login after a 401. */
function authed(user: PerfUser, send: (token: string) => Res): Res {
  const response = send(tokenFor(user));
  return response.status === 401 ? send(tokenFor(user, true)) : response;
}

/** Own-account pair in alternating direction, so balances stay near the seed. */
function pair(user: PerfUser): [number, number] {
  return exec.scenario.iterationInTest % 2 === 0 ? [user.accountA, user.accountB] : [user.accountB, user.accountA];
}

export function login_journey(data: Fixtures): void {
  const response = login(pick(data), 'login');
  check(response, {
    'login: 200 with a token': (r) => r.status === 200 && !!json<{ token?: string }>(r)?.token,
  });
}

export function account_read(data: Fixtures): void {
  const user = pick(data);
  const id = exec.scenario.iterationInTest % 2 === 0 ? user.accountA : user.accountB;
  const response = authed(user, (token) => get(`/api/v1/accounts/${id}`, { token, op: 'account_read', name: 'GET /api/v1/accounts/{id}' }));
  check(response, {
    'account read: 200 with the requested account': (r) => r.status === 200 && Number(json<{ id?: number }>(r)?.id) === id,
  });
}

export function transfer_journey(data: Fixtures): void {
  const user = pick(data);
  const [from, to] = pair(user);
  const key = crypto.randomUUID();
  const send = (token: string) =>
    post('/api/v1/transactions/transfer', {
      token,
      body: { fromAccountId: from, toAccountId: to, amount: Number(fromCents(TRANSFER_CENTS)), description: 'k6-slo' },
      headers: { 'Idempotency-Key': key },
      op: 'transfer',
      name: 'POST /api/v1/transactions/transfer',
      expect: [200, 201, 400],
    });
  const response = authed(user, send);
  if (response.status === 400) {
    transfersRejected.add(1);
    return;
  }
  const id = json<{ id?: unknown }>(response)?.id;
  if (!check(response, { 'transfer: 201 with an id': (r) => r.status === 201 && id !== undefined })) return;
  // Replay every fifth accepted key: the service must answer with the original transaction.
  if (exec.scenario.iterationInTest % 5 === 0) {
    const again = authed(user, send);
    const same = [200, 201].includes(again.status) && json<{ id?: unknown }>(again)?.id === id;
    replayMatches.add(same);
    check(again, { 'transfer replay: the original transaction id': () => same });
  }
}

export function movement(data: Fixtures): void {
  const user = pick(data);
  const [from, to] = pair(user);
  const submitted = submitMovement(tokenFor(user), transfer(from, to, TRANSFER_CENTS));
  if (submitted.id && exec.scenario.iterationInTest % 5 === 0) {
    replayMatches.add(replay(tokenFor(user), submitted));
  }
}

export function statement_export(data: Fixtures): void {
  const user = pick(data);
  const response = authed(user, (token) =>
    post(`/api/v1/accounts/${user.accountA}/export-statement`, {
      token,
      op: 'statement_export',
      name: 'POST /api/v1/accounts/{id}/export-statement',
      timeout: '30s',
    }));
  check(response, {
    // "exported" when S3 is configured, "generated" when the stack has no bucket.
    'statement export: 200, exported or generated': (r) =>
      r.status === 200 && ['exported', 'generated'].includes(json<{ status?: string }>(r)?.status ?? ''),
  });
}

export function teardown(data: Fixtures): void {
  // Transfers and movements stay inside each customer's own pair, so total == seed.
  verifyCorrectness(relogin(data), { conserved: true });
}
