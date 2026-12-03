import { toCents } from './config.ts';
import { callWithRetry, get, json, type Res } from './http.ts';

export interface ExactBalances {
  currency: string;
  postedCents: number;
  heldCents: number;
  availableCents: number;
  asOf: string;
  postingCoverageStart?: string;
}

interface ExactBalancesBody {
  currency: string;
  postedBalance: string;
  heldAmount: string;
  availableBalance: string;
  asOf: string;
  postingCoverageStart?: string;
}

/** GET /api/v2/accounts/{id}/balances: exact decimal strings, plus held funds and coverage. */
export function readExactBalances(token: string, accountId: number, op = 'read', retry = false): ExactBalances | null {
  const options = { token, op, name: 'GET /api/v2/accounts/{id}/balances' };
  const path = `/api/v2/accounts/${accountId}/balances`;
  const response = retry ? callWithRetry('GET', path, options) : get(path, options);
  return parseExactBalances(response);
}

export function parseExactBalances(response: Res): ExactBalances | null {
  if (response.status !== 200) return null;
  const body = json<ExactBalancesBody>(response);
  if (!body) return null;
  return {
    currency: body.currency,
    postedCents: toCents(body.postedBalance),
    heldCents: toCents(body.heldAmount),
    availableCents: toCents(body.availableBalance),
    asOf: body.asOf,
    postingCoverageStart: body.postingCoverageStart,
  };
}
