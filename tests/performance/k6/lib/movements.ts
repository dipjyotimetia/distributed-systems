// Movement helpers for POST /api/v1/movements and GET /api/v1/movements/{id}.
//
// Every submission carries a fresh uuid Idempotency-Key. The only way to reuse a key is
// replay()/conflict(), which resend the key of an earlier Submitted on purpose.
import { check, sleep } from 'k6';
import { config, fromCents, toCents } from './config.ts';
import { callWithRetry, get, json, post, type Res } from './http.ts';
import { movementOutcomes, movementPollTimeouts, movementPostedMs, replaysConfirmed } from './metrics.ts';

export type MovementType = 'DEPOSIT' | 'WITHDRAWAL' | 'TRANSFER';
export type MovementStatus = 'PENDING' | 'POSTED' | 'REJECTED';

export interface MovementIntent {
  type: MovementType;
  fromAccountId?: number;
  toAccountId?: number;
  money: { currency: string; amount: string };
  description?: string;
}

export interface MovementOutcome {
  id: string;
  status: MovementStatus;
  reasonCode?: string;
}

export interface Submitted {
  key: string;
  intent: MovementIntent;
  response: Res;
  /** Movement id from the 202 body, undefined when the submit was not accepted. */
  id?: string;
  /** Client clock at submit time, for movement_posted_ms. */
  startedAt: number;
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const DESCRIPTION = 'k6-perf';

export function deposit(toAccountId: number, cents: number): MovementIntent {
  return { type: 'DEPOSIT', toAccountId, money: { currency: config.currency, amount: fromCents(cents) }, description: DESCRIPTION };
}

export function withdrawal(fromAccountId: number, cents: number): MovementIntent {
  return { type: 'WITHDRAWAL', fromAccountId, money: { currency: config.currency, amount: fromCents(cents) }, description: DESCRIPTION };
}

export function transfer(fromAccountId: number, toAccountId: number, cents: number): MovementIntent {
  return {
    type: 'TRANSFER',
    fromAccountId,
    toAccountId,
    money: { currency: config.currency, amount: fromCents(cents) },
    description: DESCRIPTION,
  };
}

/** The same intent with one cent more: same key + this intent must yield 409. */
function differentIntent(intent: MovementIntent): MovementIntent {
  const cents = toCents(intent.money.amount) + 1;
  return { ...intent, money: { ...intent.money, amount: fromCents(cents) } };
}

export interface SubmitOptions {
  op?: string;
  paceMs?: number;
  /** setup()/teardown() only: retry transient failures. */
  retry?: boolean;
}

function accepted(response: Res): { id?: string; located: boolean } {
  const body = json<MovementOutcome>(response);
  const location = response.headers['Location'] ?? response.headers['location'] ?? '';
  return { id: body?.id, located: !!body?.id && location.endsWith(`/api/v1/movements/${body.id}`) };
}

/** Submits a movement with a new uuid Idempotency-Key and checks the 202 contract. */
export function submitMovement(token: string, intent: MovementIntent, options: SubmitOptions = {}): Submitted {
  const key = crypto.randomUUID();
  const startedAt = Date.now();
  const request = {
    token,
    body: intent,
    headers: { 'Idempotency-Key': key },
    op: options.op ?? 'movement_submit',
    name: 'POST /api/v1/movements',
    paceMs: options.paceMs,
  };
  const response = options.retry ? callWithRetry('POST', '/api/v1/movements', request) : post('/api/v1/movements', request);
  const { id, located } = accepted(response);
  check(response, { 'movement submit: 202 accepted': (r) => r.status === 202 });
  if (response.status === 202) {
    check(response, { 'movement submit: id in body, Location points at it': () => located && UUID.test(id ?? '') });
  }
  return { key, intent, response, id: response.status === 202 ? id : undefined, startedAt };
}

/** Resends the same key and the same intent. The service must answer with the same movement id. */
export function replay(token: string, original: Submitted, options: SubmitOptions = {}): boolean {
  const response = post('/api/v1/movements', {
    token,
    body: original.intent,
    headers: { 'Idempotency-Key': original.key },
    op: 'movement_replay',
    name: 'POST /api/v1/movements',
    paceMs: options.paceMs,
  });
  const { id } = accepted(response);
  const same = response.status === 202 && !!original.id && id === original.id;
  check(response, {
    'idempotent replay: 202 with the original movement id': () => same,
  });
  if (same) replaysConfirmed.add(1);
  return same;
}

/** Same key, different intent: the service must refuse with 409 IDEMPOTENCY_KEY_REUSED. */
export function conflict(token: string, original: Submitted, options: SubmitOptions = {}): void {
  const response = post('/api/v1/movements', {
    token,
    body: differentIntent(original.intent),
    headers: { 'Idempotency-Key': original.key },
    op: 'movement_conflict',
    name: 'POST /api/v1/movements',
    expect: [409], // the refusal is the intended outcome, so it must not count as a failed request
    paceMs: options.paceMs,
  });
  check(response, {
    'key reuse with a different intent: 409 IDEMPOTENCY_KEY_REUSED': (r) =>
      r.status === 409 && json<{ code?: string }>(r)?.code === 'IDEMPOTENCY_KEY_REUSED',
  });
}

export interface Settled {
  status: MovementStatus | 'ERROR';
  reasonCode?: string;
  elapsedMs: number;
}

/**
 * Polls GET /api/v1/movements/{id} until the movement is POSTED or REJECTED, or the timeout
 * passes. Records movement_posted_ms for POSTED movements and counts timeouts, so a slow
 * posting worker shows up as latency first and as timeouts when it falls behind.
 */
export function awaitOutcome(
  token: string,
  submitted: Submitted,
  options: { timeoutMs?: number; intervalMs?: number; paceMs?: number; retry?: boolean; op?: string; record?: boolean } = {},
): Settled {
  const timeoutMs = options.timeoutMs ?? config.pollTimeoutMs;
  const intervalMs = options.intervalMs ?? config.pollIntervalMs;
  const path = `/api/v1/movements/${submitted.id}`;
  const record = options.record ?? true;
  const request = { token, op: options.op ?? 'movement_poll', name: 'GET /api/v1/movements/{id}', paceMs: options.paceMs };
  for (;;) {
    const response = options.retry ? callWithRetry('GET', path, request) : get(path, request);
    const outcome = response.status === 200 ? json<MovementOutcome>(response) : null;
    if (!outcome) {
      check(response, { 'movement poll: 200 with an outcome': () => false });
      return { status: 'ERROR', elapsedMs: Date.now() - submitted.startedAt };
    }
    if (outcome.status !== 'PENDING') {
      const elapsedMs = Date.now() - submitted.startedAt;
      if (record) {
        movementOutcomes.add(1, { status: outcome.status, reason: outcome.reasonCode ?? 'none' });
        if (outcome.status === 'POSTED') movementPostedMs.add(elapsedMs);
      }
      return { status: outcome.status, reasonCode: outcome.reasonCode, elapsedMs };
    }
    if (Date.now() - submitted.startedAt >= timeoutMs) {
      if (record) movementPollTimeouts.add(1);
      return { status: 'PENDING', reasonCode: outcome.reasonCode, elapsedMs: Date.now() - submitted.startedAt };
    }
    sleep(intervalMs / 1000);
  }
}
