// setup(): creates N users, each with two accounts and a seed deposit on each account.
//
// Users are created per run (unique names), never reused, so a run starts from known balances
// and the teardown reconciliation can be exact. Setup traffic is tagged op=setup_* and is
// excluded from every latency threshold.
import http from 'k6/http';
import { config, fromCents } from './config.ts';
import { readExactBalances } from './accounts.ts';
import { callWithRetry, describe, json, type Res } from './http.ts';
import { awaitOutcome, submitMovement, transfer, deposit } from './movements.ts';

export interface PerfUser {
  idx: number;
  username: string;
  userId: number;
  token: string;
  accountA: number;
  accountB: number;
}

export interface Fixtures {
  runId: string;
  currency: string;
  /** Seed deposited into EACH of a user's two accounts, in cents. */
  seedCents: number;
  users: PerfUser[];
  /** posting_coverage.starts_at as reported by /api/v2/accounts/{id}/balances. */
  postingCoverageStart?: string;
}

function fail(message: string): never {
  throw new Error(`setup failed: ${message}`);
}

function chunk<T>(items: T[], size: number): T[][] {
  const chunks: T[][] = [];
  for (let i = 0; i < items.length; i += size) chunks.push(items.slice(i, i + size));
  return chunks;
}

const JSON_HEADERS = { 'Content-Type': 'application/json', Accept: 'application/json' };

/** Runs one request per item in parallel (http.batch), then retries only the transient failures. */
function batchPost<T>(items: T[], build: (item: T) => { path: string; body: unknown; token?: string; name: string; op: string }): Res[] {
  const responses: Res[] = [];
  for (const group of chunk(items, config.setupBatch)) {
    const specs = group.map((item) => {
      const request = build(item);
      return {
        method: 'POST' as const,
        url: `${config.baseUrl}${request.path}`,
        body: JSON.stringify(request.body),
        params: {
          headers: request.token ? { ...JSON_HEADERS, Authorization: `Bearer ${request.token}` } : JSON_HEADERS,
          tags: { op: request.op, name: request.name },
        },
      };
    });
    const results = http.batch(specs) as Res[];
    results.forEach((result, i) => {
      if ([0, 429, 502, 503, 504].includes(result.status)) {
        const request = build(group[i]);
        results[i] = callWithRetry('POST', request.path, {
          token: request.token,
          body: request.body,
          op: request.op,
          name: request.name,
        });
      }
    });
    responses.push(...results);
  }
  return responses;
}

export function provisionUsers(count: number): Fixtures {
  assertGatewayReachable();
  const runId = `${Date.now().toString(36)}${Math.floor(Math.random() * 1296).toString(36)}`;
  const users: PerfUser[] = [];
  const indexes = Array.from({ length: count }, (_, i) => i);
  const identity = (i: number) => ({
    username: `perf_${runId}_${i}`,
    email: `perf_${runId}_${i}@example.test`,
  });

  // 1. Register. 409 is accepted only because a retried request may already have succeeded.
  const registered = batchPost(indexes, (i) => ({
    path: '/api/v1/users/register',
    body: { ...identity(i), password: config.password },
    name: 'POST /api/v1/users/register',
    op: 'setup_auth',
  }));
  registered.forEach((response, i) => {
    if (response.status !== 201 && response.status !== 409) fail(`register user ${i}: ${describe(response)}`);
  });

  // 2. Log in for a bearer token.
  const logins = batchPost(indexes, (i) => ({
    path: '/api/v1/users/login',
    body: { usernameOrEmail: identity(i).username, password: config.password },
    name: 'POST /api/v1/users/login',
    op: 'setup_auth',
  }));
  const sessions = logins.map((response, i) => {
    const body = response.status === 200 ? json<{ token?: string; id?: number }>(response) : null;
    if (!body?.token || typeof body.id !== 'number') fail(`login user ${i}: ${describe(response)}`);
    return { token: body.token, userId: body.id };
  });

  // 3. Two accounts per user, in the currency the movements will use.
  const accountIds = (accountType: string) =>
    batchPost(indexes, (i) => ({
      path: '/api/v1/accounts',
      body: { accountType, currency: config.currency },
      token: sessions[i].token,
      name: 'POST /api/v1/accounts',
      op: 'setup_accounts',
    })).map((response, i) => {
      const body = response.status === 201 ? json<{ id?: number }>(response) : null;
      if (typeof body?.id !== 'number') fail(`create ${accountType} account for user ${i}: ${describe(response)}`);
      return body.id;
    });
  const checking = accountIds('CHECKING');
  const savings = accountIds('SAVINGS');

  for (const i of indexes) {
    users.push({
      idx: i,
      username: identity(i).username,
      userId: sessions[i].userId,
      token: sessions[i].token,
      accountA: checking[i],
      accountB: savings[i],
    });
  }

  // 4. Seed deposit on each account, then wait until the posting worker has applied them all.
  const seeds = users.flatMap((user) =>
    [user.accountA, user.accountB].map((account) =>
      submitMovement(user.token, deposit(account, config.seedCents), { op: 'setup_seed', retry: true }),
    ),
  );
  seeds.forEach((seed, n) => {
    if (!seed.id) fail(`seed deposit ${n} was not accepted: ${describe(seed.response)}`);
  });
  seeds.forEach((seed, n) => {
    const user = users[Math.floor(n / 2)];
    const settled = awaitOutcome(user.token, seed, { timeoutMs: 90000, op: 'setup_poll', record: false, retry: true });
    if (settled.status !== 'POSTED') {
      fail(`seed deposit for user ${user.idx} ended ${settled.status} ${settled.reasonCode ?? ''} after ${settled.elapsedMs} ms`);
    }
  });

  // 5. Verify the starting position the teardown reconciliation depends on.
  let postingCoverageStart: string | undefined;
  for (const user of users) {
    for (const account of [user.accountA, user.accountB]) {
      const balances = readExactBalances(user.token, account, 'setup_check', true);
      if (!balances) fail(`cannot read balances of account ${account} (user ${user.idx})`);
      if (balances.postedCents !== config.seedCents || balances.heldCents !== 0) {
        fail(`account ${account} starts at ${fromCents(balances.postedCents)} held ${fromCents(balances.heldCents)}, expected ${fromCents(config.seedCents)}`);
      }
      postingCoverageStart = postingCoverageStart ?? balances.postingCoverageStart;
    }
  }

  preflightTransfers(users[0]);

  console.log(`setup: run ${runId}, ${count} users, seed ${fromCents(config.seedCents)} ${config.currency} per account`);
  return { runId, currency: config.currency, seedCents: config.seedCents, users, postingCoverageStart };
}

/**
 * A transfer A->B then B->A for one user, so the run fails fast and clearly when transfers
 * cannot post. Transfers call a compliance provider; if it is unreachable (the default Compose
 * stack points it at api.complyadvantage.com with a dummy key) they stay PENDING with
 * SCREENING_UNAVAILABLE and every transfer in the load scenarios would time out.
 */
function preflightTransfers(user: PerfUser): void {
  for (const [from, to] of [
    [user.accountA, user.accountB],
    [user.accountB, user.accountA],
  ]) {
    const submitted = submitMovement(user.token, transfer(from, to, 100), { op: 'setup_seed', retry: true });
    if (!submitted.id) fail(`preflight transfer was not accepted: ${describe(submitted.response)}`);
    const settled = awaitOutcome(user.token, submitted, { timeoutMs: 20000, op: 'setup_poll', record: false, retry: true });
    if (settled.status !== 'POSTED') {
      fail(
        `preflight transfer ended ${settled.status} ${settled.reasonCode ?? ''}. ` +
          'Transfers need a reachable compliance provider and ERROR_SPIKE_ENABLED=false on transactions-service; ' +
          'start the stack with tests/performance/k6/compose.perf.yml (see README).',
      );
    }
  }
}

/** Unauthenticated probe so setup() fails with a clear message before it builds any fixtures. */
export function assertGatewayReachable(): void {
  const response = http.get(`${config.baseUrl}/actuator/health`, { tags: { op: 'setup_health', name: 'GET /actuator/health' } });
  if (response.status !== 200) {
    fail(`gateway at ${config.baseUrl} is not healthy: ${response.status} ${response.error ?? ''}`);
  }
}

/**
 * Fresh bearer tokens for every user. Access tokens live 15 minutes, so a scenario that can run
 * longer (slo.ts with a long HOLD, for chaos experiments) calls this before its teardown.
 */
export function relogin(fixtures: Fixtures): Fixtures {
  const logins = batchPost(fixtures.users, (user) => ({
    path: '/api/v1/users/login',
    body: { usernameOrEmail: user.username, password: config.password },
    name: 'POST /api/v1/users/login',
    op: 'setup_auth',
  }));
  const users = fixtures.users.map((user, i) => {
    const token = logins[i].status === 200 ? json<{ token?: string }>(logins[i])?.token : undefined;
    if (!token) fail(`re-login user ${user.idx}: ${describe(logins[i])}`);
    return { ...user, token };
  });
  return { ...fixtures, users };
}
