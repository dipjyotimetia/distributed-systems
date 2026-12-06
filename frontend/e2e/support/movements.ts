import { randomUUID } from 'node:crypto';
import { type APIRequestContext, expect } from '@playwright/test';

export type MovementIntent = {
  type: 'DEPOSIT' | 'WITHDRAWAL' | 'TRANSFER';
  fromAccountId?: number;
  toAccountId?: number;
  money: { currency: string; amount: string };
  description?: string;
};

export type MovementOutcome = {
  id: string;
  status: 'PENDING' | 'POSTED' | 'REJECTED';
  reasonCode?: string;
};

/**
 * Submits a money movement through the Next.js route (the only money-movement path the UI
 * uses) and waits until it is POSTED or REJECTED.
 */
export async function moveMoney(
  request: APIRequestContext,
  intent: MovementIntent,
  timeout = 30000,
): Promise<MovementOutcome> {
  const submitted = await request.post('/api/v1/movements', {
    headers: { 'Idempotency-Key': randomUUID() },
    data: intent,
  });
  expect([200, 201, 202]).toContain(submitted.status());
  let outcome = (await submitted.json()) as MovementOutcome;
  await expect
    .poll(
      async () => {
        if (outcome.status !== 'PENDING') return outcome.status;
        const current = await request.get('/api/v1/movements/' + outcome.id);
        expect(current.status()).toBe(200);
        outcome = (await current.json()) as MovementOutcome;
        return outcome.status;
      },
      { timeout },
    )
    .not.toBe('PENDING');
  return outcome;
}
