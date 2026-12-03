// Read-path operations, all tagged op=read so one threshold covers them.
import { check } from 'k6';
import { get, json } from './http.ts';
import type { PerfUser } from './fixtures.ts';

type Read = (user: PerfUser, paceMs?: number) => void;

const account = (user: PerfUser) => (Math.random() < 0.5 ? user.accountA : user.accountB);

export const legacyBalance: Read = (user, paceMs) => {
  const id = account(user);
  const response = get(`/api/v1/accounts/${id}/balance`, { token: user.token, op: 'read', name: 'GET /api/v1/accounts/{id}/balance', paceMs });
  check(response, {
    'GET balance: 200 with a numeric balance': (r) => r.status === 200 && typeof json<{ balance?: number }>(r)?.balance === 'number',
  });
};

export const exactBalances: Read = (user, paceMs) => {
  const id = account(user);
  const response = get(`/api/v2/accounts/${id}/balances`, { token: user.token, op: 'read', name: 'GET /api/v2/accounts/{id}/balances', paceMs });
  check(response, {
    'GET balances: 200 with exact decimal strings': (r) => {
      const body = r.status === 200 ? json<{ postedBalance?: string; availableBalance?: string }>(r) : null;
      return typeof body?.postedBalance === 'string' && typeof body?.availableBalance === 'string';
    },
  });
};

export const recentTransactions: Read = (user, paceMs) => {
  const response = get('/api/v1/transactions/recent?limit=10', { token: user.token, op: 'read', name: 'GET /api/v1/transactions/recent', paceMs });
  check(response, { 'GET recent: 200 with a list': (r) => r.status === 200 && Array.isArray(json<unknown[]>(r)) });
};

export const transactionSummary: Read = (user, paceMs) => {
  const response = get('/api/v1/transactions/summary', { token: user.token, op: 'read', name: 'GET /api/v1/transactions/summary', paceMs });
  check(response, {
    'GET summary: 200 with totals': (r) => r.status === 200 && typeof json<{ totalTransactions?: number }>(r)?.totalTransactions === 'number',
  });
};

const ALL: Read[] = [legacyBalance, exactBalances, recentTransactions, transactionSummary];

/** Every read once, in a fixed order (smoke). */
export function readEverything(user: PerfUser, paceMs?: number): void {
  for (const read of ALL) read(user, paceMs);
}

/** One read chosen at random (load, stress). Weighted toward the balance endpoints. */
export function readOne(user: PerfUser): void {
  const roll = Math.random();
  if (roll < 0.3) legacyBalance(user);
  else if (roll < 0.6) exactBalances(user);
  else if (roll < 0.85) recentTransactions(user);
  else transactionSummary(user);
}
