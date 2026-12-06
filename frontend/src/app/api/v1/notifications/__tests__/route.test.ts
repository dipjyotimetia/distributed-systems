/** @jest-environment node */

import { NextRequest } from 'next/server';
import { GET } from '../route';

const originalFetch = global.fetch;
const mockFetch = jest.fn();

beforeEach(() => {
  global.fetch = mockFetch;
  mockFetch.mockReset();
});
afterAll(() => {
  global.fetch = originalFetch;
});

test('requires a session and forwards it to the customer inbox through the gateway', async () => {
  expect(
    (await GET(new NextRequest('http://localhost/api/v1/notifications')))
      .status,
  ).toBe(401);
  mockFetch.mockResolvedValueOnce(
    new Response('[]', {
      status: 200,
      headers: { 'content-type': 'application/json' },
    }),
  );
  const result = await GET(
    new NextRequest('http://localhost/api/v1/notifications', {
      headers: { authorization: 'Bearer session' },
    }),
  );
  expect(result.status).toBe(200);
  expect(await result.json()).toEqual([]);
  const [url, init] = mockFetch.mock.calls[0];
  expect(url).toBe('http://localhost:8080/api/v1/notifications/me');
  expect(init.method).toBe('GET');
  expect(init.headers.get('authorization')).toBe('Bearer session');
  expect(init.headers.get('traceparent')).toMatch(
    /^00-[a-f0-9]{32}-[a-f0-9]{16}-01$/,
  );
  expect(result.headers.get('x-trace-id')).toMatch(/^[a-f0-9]{32}$/);
});

test('reports an unreachable gateway', async () => {
  mockFetch.mockRejectedValueOnce(new Error('offline'));
  const result = await GET(
    new NextRequest('http://localhost/api/v1/notifications', {
      headers: { authorization: 'Bearer session' },
    }),
  );
  expect(result.status).toBe(502);
});
