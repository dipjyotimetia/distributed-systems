// Smoke: 1-2 VUs for about a minute. The CI gate (make perf-smoke).
//
// Not a load test. It proves the whole money path works end to end and the latency
// thresholds hold at idle, with exact assertions a load test cannot afford:
//
//  - each VU owns one user exclusively, so it can track that user's balances itself and
//    assert the exact posted balance after every movement;
//  - every iteration deposits, transfers and withdraws, replays a key, and probes the
//    contract's intended 4xx paths (409 key reuse, 404, 400, 401);
//  - teardown reconciles every user's ledger with the COMPLETED movement history and checks
//    the outbox and pending-movement backlog in Prometheus.
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { amounts, config, fromCents } from './lib/config.ts';
import { readExactBalances } from './lib/accounts.ts';
import { provisionUsers, type Fixtures, type PerfUser } from './lib/fixtures.ts';
import { get, post } from './lib/http.ts';
import { awaitOutcome, conflict, deposit, replay, submitMovement, transfer, withdrawal } from './lib/movements.ts';
import { readEverything } from './lib/reads.ts';
import { verifyCorrectness } from './lib/reconcile.ts';
import { commonThresholds, merge, movementThresholds } from './lib/thresholds.ts';

export const options = {
  scenarios: {
    smoke: { executor: 'constant-vus', vus: config.vus, duration: config.duration, gracefulStop: '30s' },
  },
  thresholds: merge(commonThresholds(), movementThresholds()),
  setupTimeout: '5m',
  teardownTimeout: '10m',
};

export function setup(): Fixtures {
  return provisionUsers(config.users || config.vus);
}

// Per-VU state: this VU is the only writer to its user's accounts, so it knows what they hold.
let expected: { a: number; b: number } | null = null;

export default function (data: Fixtures): void {
  const user = data.users[(exec.vu.idInTest - 1) % data.users.length];
  const pace = config.paceMs;

  if (!expected) {
    const a = readExactBalances(user.token, user.accountA, 'read');
    const b = readExactBalances(user.token, user.accountB, 'read');
    if (!a || !b) throw new Error(`user ${user.idx}: cannot read starting balances`);
    expected = { a: a.postedCents, b: b.postedCents };
  }

  readEverything(user, pace);

  // Deposit into A.
  const dep = submitMovement(user.token, deposit(user.accountA, amounts.deposit), { paceMs: pace });
  const depOutcome = dep.id ? awaitOutcome(user.token, dep, { paceMs: pace }) : null;
  const deposited = depOutcome?.status === 'POSTED';
  check(depOutcome, { 'deposit reaches POSTED': (o) => o?.status === 'POSTED' });
  if (deposited) expected.a += amounts.deposit;

  // Transfer A -> B.
  const transferCents = amounts.transferMin;
  const tr = submitMovement(user.token, transfer(user.accountA, user.accountB, transferCents), { paceMs: pace });
  const trOutcome = tr.id ? awaitOutcome(user.token, tr, { paceMs: pace }) : null;
  check(trOutcome, { 'transfer reaches POSTED': (o) => o?.status === 'POSTED' });
  if (trOutcome?.status === 'POSTED') {
    expected.a -= transferCents;
    expected.b += transferCents;
  }

  // Withdraw the deposited amount back out of A.
  const wd = submitMovement(user.token, withdrawal(user.accountA, amounts.withdrawal), { paceMs: pace });
  const wdOutcome = wd.id ? awaitOutcome(user.token, wd, { paceMs: pace }) : null;
  check(wdOutcome, { 'withdrawal reaches POSTED': (o) => o?.status === 'POSTED' });
  if (wdOutcome?.status === 'POSTED') expected.a -= amounts.withdrawal;

  // Exact balances: after every movement settled, the ledger must show precisely what this
  // VU's own POSTED outcomes add up to, with nothing held.
  const a = readExactBalances(user.token, user.accountA, 'read');
  const b = readExactBalances(user.token, user.accountB, 'read');
  check(null, {
    'exact balances match the VU-tracked expectation': () =>
      !!a && !!b && a.postedCents === expected!.a && b.postedCents === expected!.b,
    'no funds held once movements settled': () => !!a && !!b && a.heldCents === 0 && b.heldCents === 0,
  });
  if (a && b && (a.postedCents !== expected.a || b.postedCents !== expected.b)) {
    console.error(
      `balance mismatch for user ${user.idx}: A ${fromCents(a.postedCents)} (expected ${fromCents(expected.a)}), B ${fromCents(b.postedCents)} (expected ${fromCents(expected.b)})`,
    );
  }

  // Idempotency: the same key and intent returns the same id; the same key with a different
  // intent is refused with 409.
  if (dep.id) {
    replay(user.token, dep, { paceMs: pace });
    conflict(user.token, dep, { paceMs: pace });
  }

  contractProbes(user, pace);
  sleep(config.thinkSeconds);
}

/** Intended failures. Each declares its expected status so it is not counted as a failed request. */
function contractProbes(user: PerfUser, pace: number): void {
  const { token } = user;
  const unknown = get(`/api/v1/movements/${crypto.randomUUID()}`, {
    token,
    op: 'probe',
    name: 'GET /api/v1/movements/{id}',
    expect: [404],
    paceMs: pace,
  });
  check(unknown, { 'unknown movement id: 404': (r) => r.status === 404 });

  const noKey = post('/api/v1/movements', {
    token,
    body: deposit(user.accountA, amounts.deposit), // valid in every way except the missing key
    op: 'probe',
    name: 'POST /api/v1/movements',
    expect: [400],
    paceMs: pace,
  });
  check(noKey, { 'movement without Idempotency-Key: 400': (r) => r.status === 400 });

  const anonymous = get('/api/v1/transactions/recent', {
    op: 'probe',
    name: 'GET /api/v1/transactions/recent',
    expect: [401],
    paceMs: pace,
  });
  check(anonymous, { 'request without a token: 401': (r) => r.status === 401 });
}

export function teardown(data: Fixtures): void {
  // Smoke deposits and withdraws, so the pair total is not conserved; the ledger is instead
  // reconciled against the COMPLETED deposits and withdrawals.
  verifyCorrectness(data, { conserved: false });
}
