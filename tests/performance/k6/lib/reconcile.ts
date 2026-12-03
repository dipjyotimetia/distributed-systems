// teardown(): correctness under load.
//
// k6 teardown() receives only what setup() returned. VU memory and metric values never reach
// it, so nothing here relies on counting what the VUs did. Instead every check compares two
// independent server-side records, and a movement mix that makes the expected result known:
//
//  1. Ledger vs. movement history. accounts-service owns the balances; transactions-service
//     owns the record of COMPLETED movements. For each user, the posted balance of both
//     accounts must equal the sum of COMPLETED deposits minus COMPLETED withdrawals (the seed
//     deposits are among them, and transfers net out because both legs are the user's own).
//     That is "seed plus the net deposits and withdrawals that succeeded", read from the
//     system of record instead of tracked in the VU.
//  2. Conservation. Where a scenario only moves money between a user's own two accounts
//     (load, stress), the pair total must equal exactly the seed, whatever succeeded.
//  3. No leaked holds. After the backlog drains, held funds are zero and available == posted.
//
// Movements are asynchronous, so the check polls until every user reconciles or the drain
// budget runs out; whatever still disagrees then is reported as a violation.
import { check, sleep } from 'k6';
import { config, fromCents, toCents } from './config.ts';
import { readExactBalances } from './accounts.ts';
import type { Fixtures, PerfUser } from './fixtures.ts';
import { callWithRetry, json } from './http.ts';
import { correctnessViolations } from './metrics.ts';
import { assertBacklogDrained } from './prometheus.ts';

interface HistoryEntry {
  amount: number;
  type: string;
  status: string;
}

const PAGE_SIZE = 100;

/** Sum of COMPLETED movements of one type for the user, in cents. Null when unreadable. */
function completedTotal(user: PerfUser, type: 'DEPOSIT' | 'WITHDRAWAL'): number | null {
  let total = 0;
  for (let page = 0; page < 1000; page++) {
    const response = callWithRetry('GET', `/api/v1/transactions?type=${type}&status=COMPLETED&page=${page}&size=${PAGE_SIZE}`, {
      token: user.token,
      op: 'teardown',
      name: 'GET /api/v1/transactions',
    });
    if (response.status !== 200) return null;
    const body = json<{ content?: HistoryEntry[] } | HistoryEntry[]>(response);
    const entries = Array.isArray(body) ? body : body?.content;
    if (!entries) return null;
    for (const entry of entries) total += toCents(entry.amount);
    if (entries.length < PAGE_SIZE || Array.isArray(body)) break;
  }
  return total;
}

/** Problems found for one user right now (empty = consistent). */
function inspect(user: PerfUser, fixtures: Fixtures, conserved: boolean): string[] {
  const a = readExactBalances(user.token, user.accountA, 'teardown', true);
  const b = readExactBalances(user.token, user.accountB, 'teardown', true);
  if (!a || !b) return ['balances unreadable'];
  const problems: string[] = [];
  const total = a.postedCents + b.postedCents;
  const seedTotal = 2 * fixtures.seedCents;

  const deposits = completedTotal(user, 'DEPOSIT');
  const withdrawals = completedTotal(user, 'WITHDRAWAL');
  if (deposits === null || withdrawals === null) {
    problems.push('transaction history unreadable');
  } else {
    const expected = deposits - withdrawals;
    if (total !== expected) {
      problems.push(
        `ledger ${fromCents(total)} != seed ${fromCents(seedTotal)} + net COMPLETED deposits/withdrawals ${fromCents(expected - seedTotal)} = ${fromCents(expected)}`,
      );
    }
  }
  if (conserved && total !== seedTotal) {
    problems.push(`pair total ${fromCents(total)} != seed ${fromCents(seedTotal)} (transfers must conserve money)`);
  }
  for (const [label, balance] of [['A', a], ['B', b]] as const) {
    if (balance.heldCents !== 0) problems.push(`account ${label} still holds ${fromCents(balance.heldCents)}`);
    if (balance.availableCents !== balance.postedCents - balance.heldCents) {
      problems.push(`account ${label} available ${fromCents(balance.availableCents)} != posted - held`);
    }
    if (balance.postedCents < 0) problems.push(`account ${label} is negative: ${fromCents(balance.postedCents)}`);
  }
  return problems;
}

export interface TeardownOptions {
  /** True when the scenario only moves money between each user's own two accounts. */
  conserved: boolean;
  drainSeconds?: number;
  /** Also assert the Prometheus outbox and pending-movement gauges (default true). */
  backlog?: boolean;
}

/** Runs all teardown assertions. Failures raise correctness_violations and checks, failing the run. */
export function verifyCorrectness(fixtures: Fixtures, options: TeardownOptions): void {
  const drainSeconds = options.drainSeconds ?? config.drainTimeoutSeconds;
  const deadline = Date.now() + drainSeconds * 1000;
  let pending = fixtures.users.slice();
  const problems = new Map<number, string[]>();

  for (;;) {
    pending = pending.filter((user) => {
      const found = inspect(user, fixtures, options.conserved);
      if (found.length === 0) {
        problems.delete(user.idx);
        return false;
      }
      problems.set(user.idx, found);
      return true;
    });
    if (pending.length === 0 || Date.now() >= deadline) break;
    sleep(2);
  }

  for (const user of pending) {
    correctnessViolations.add(1, { kind: 'ledger' });
    console.error(`ledger violation, user ${user.idx} (${user.username}, accounts ${user.accountA}/${user.accountB}): ${(problems.get(user.idx) ?? []).join('; ')}`);
  }
  check(null, {
    [`teardown: every user's ledger reconciles with COMPLETED movements${options.conserved ? ' and conserves the seed' : ''}`]: () =>
      pending.length === 0,
  });
  if (pending.length === 0) {
    console.log(`reconciliation: ${fixtures.users.length} users consistent (${options.conserved ? 'conserved, ' : ''}no holds)`);
  }

  if (options.backlog === false) return;
  const drained = assertBacklogDrained(drainSeconds);
  check(null, {
    [`teardown: outbox and pending-movement age <= ${config.maxOldestSeconds} s`]: () => drained,
  });
}
