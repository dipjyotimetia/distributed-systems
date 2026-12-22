/** @jest-environment node */

import { NextRequest } from 'next/server';
import { PATCH as rename } from '@/app/api/v1/accounts/[id]/nickname/route';
import { GET as biller } from '@/app/api/v1/transactions/billers/[billerCode]/route';
import { DELETE as removePayee } from '@/app/api/v1/transactions/payees/[payeeId]/route';
import { POST as pay } from '@/app/api/v1/transactions/payments/route';
import { GET as spending } from '@/app/api/v1/transactions/spending/route';

const authorization = 'Bearer fixture';
const payeeId = '5c11a3a3-f4ac-4d53-b582-abee1faee09b';
const params = <T>(value: T) => ({ params: Promise.resolve(value) });
let upstream: jest.SpyInstance;

beforeEach(() => {
  upstream = jest
    .spyOn(globalThis, 'fetch')
    .mockImplementation(async () => Response.json({ ok: true }));
});
afterEach(() => jest.restoreAllMocks());

const sent = () => {
  const [url, init] = upstream.mock.calls[0];
  return {
    url: String(url),
    method: init.method,
    headers: new Headers(init.headers),
    body: init.body && new TextDecoder().decode(init.body),
  };
};

test('a payment forwards the token, the idempotency key and the body', async () => {
  await pay(
    new NextRequest('http://localhost', {
      method: 'POST',
      headers: {
        authorization,
        'content-type': 'application/json',
        'idempotency-key': 'pay-1',
      },
      body: '{"amount":"1.00"}',
    }),
  );
  expect(sent().url).toMatch(/\/api\/v1\/transactions\/payments$/);
  expect(sent().headers.get('authorization')).toBe(authorization);
  expect(sent().headers.get('idempotency-key')).toBe('pay-1');
  expect(sent().body).toBe('{"amount":"1.00"}');
});

test('renaming an account sends the PATCH body', async () => {
  await rename(
    new NextRequest('http://localhost', {
      method: 'PATCH',
      headers: { authorization, 'content-type': 'application/json' },
      body: '{"nickname":"Bills"}',
    }),
    params({ id: '7' }),
  );
  expect(sent().method).toBe('PATCH');
  expect(sent().url).toMatch(/\/api\/v1\/accounts\/7\/nickname$/);
  expect(sent().body).toBe('{"nickname":"Bills"}');
});

test('removing a payee passes the empty 204 through', async () => {
  upstream.mockResolvedValue(new Response(null, { status: 204 }));
  const response = await removePayee(
    new NextRequest('http://localhost', {
      method: 'DELETE',
      headers: { authorization },
    }),
    params({ payeeId }),
  );
  expect(response.status).toBe(204);
});

test('spending forwards only the known filters', async () => {
  await spending(
    new NextRequest(
      'http://localhost/?start=2026-12-01&end=2027-01-01&userId=9',
      { headers: { authorization } },
    ),
  );
  expect(sent().url).toMatch(/\/spending\?start=2026-12-01&end=2027-01-01$/);
});

test('malformed ids never reach the gateway', async () => {
  const request = new NextRequest('http://localhost', {
    headers: { authorization },
  });
  expect((await removePayee(request, params({ payeeId: '../x' }))).status).toBe(
    404,
  );
  expect((await biller(request, params({ billerCode: '1/2' }))).status).toBe(
    404,
  );
  expect((await rename(request, params({ id: '0' }))).status).toBe(404);
  expect(
    (await pay(new NextRequest('http://localhost', { method: 'POST' }))).status,
  ).toBe(401);
  expect(upstream).not.toHaveBeenCalled();
});
