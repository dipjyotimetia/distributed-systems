/** @jest-environment node */

import { NextRequest } from 'next/server';
import { GET as accounts } from '@/app/api/v1/accounts/route';
import { GET as statement, POST as createStatement } from '@/app/api/v1/accounts/[id]/statement-jobs/[[...jobPath]]/route';
import { sessionCookieOptions } from '@/lib/auth/session';
import { disputeProxy } from '../disputes-proxy';

const jobId = '5c11a3a3-f4ac-4d53-b582-abee1faee09b';
const accountParams = (id: string, jobPath?: string[]) => ({ params: Promise.resolve({ id, jobPath }) });
const disputeParams = (casePath?: string[]) => ({ params: Promise.resolve({ casePath }) });

afterEach(() => jest.restoreAllMocks());

test('accounts forwards the query and bearer token and preserves an upstream rejection', async () => {
  const upstream = jest.spyOn(globalThis, 'fetch').mockResolvedValue(Response.json({ message: 'Denied' }, { status: 403 }));
  const response = await accounts(new NextRequest('http://localhost/api/v1/accounts?page=2', {
    headers: { authorization: 'Bearer fixture' },
  }));
  expect(response.status).toBe(403);
  expect(await response.json()).toEqual({ message: 'Denied' });
  expect(upstream).toHaveBeenCalledWith(expect.stringContaining('/api/v1/accounts?page=2'), expect.objectContaining({
    headers: expect.objectContaining({ Authorization: 'Bearer fixture', traceparent: expect.stringMatching(/^00-[a-f0-9]{32}-[a-f0-9]{16}-01$/) }),
  }));
});

test('statement creation forwards the idempotency key and location', async () => {
  const upstream = jest.spyOn(globalThis, 'fetch').mockResolvedValue(new Response(null, {
    status: 202, headers: { location: '/statement-jobs/' + jobId },
  }));
  const response = await createStatement(new NextRequest('http://localhost', {
    method: 'POST', headers: { 'idempotency-key': 'test-job' },
  }), accountParams('7'));
  expect(response.status).toBe(202);
  expect(response.headers.get('location')).toContain(jobId);
  expect(response.headers.get('cache-control')).toBe('no-store');
  expect(new Headers(upstream.mock.calls[0][1]?.headers).get('idempotency-key')).toBe('test-job');
});

test('statement download preserves content disposition and handles gateway outages', async () => {
  const upstream = jest.spyOn(globalThis, 'fetch')
    .mockResolvedValueOnce(new Response('fixture', { headers: { 'content-disposition': 'attachment; filename=statement.json' } }))
    .mockRejectedValueOnce(new Error('offline'));
  const request = new NextRequest('http://localhost');
  const download = await statement(request, accountParams('7', [jobId, 'download']));
  expect(download.headers.get('content-disposition')).toContain('statement.json');
  expect(await download.text()).toBe('fixture');
  expect((await statement(request, accountParams('7', [jobId]))).status).toBe(502);
  expect((await statement(request, accountParams('7', ['invalid']))).status).toBe(404);
  expect(upstream).toHaveBeenCalledTimes(2);
});

test('operations dispute updates forward JSON and reject unsupported paths and bodies', async () => {
  const upstream = jest.spyOn(globalThis, 'fetch').mockResolvedValue(Response.json({ status: 'RESOLVED' }));
  const send = disputeProxy(true);
  const request = (body: string, contentType: string) => new NextRequest('http://localhost/?page=1', {
    method: 'POST', body, headers: { 'content-type': contentType, authorization: 'Bearer fixture', 'idempotency-key': 'case-1' },
  });
  expect((await send(request('{}', 'application/json'), disputeParams(['7', 'resolve']))).status).toBe(200);
  expect(upstream.mock.calls[0][0]).toContain('/api/v1/operations/disputes/7/resolve?page=1');
  expect(new Headers(upstream.mock.calls[0][1]?.headers).get('idempotency-key')).toBe('case-1');
  expect((await send(request('{}', 'text/plain'), disputeParams(['7', 'resolve']))).status).toBe(415);
  expect((await send(request('x'.repeat(16385), 'application/json'), disputeParams(['7', 'resolve']))).status).toBe(413);
  expect((await send(request('{}', 'application/json'), disputeParams(['7', 'download']))).status).toBe(404);
  expect(upstream).toHaveBeenCalledTimes(1);
});

test('four-eyes decisions are proxied without a body to operators only', async () => {
  const upstream = jest.spyOn(globalThis, 'fetch').mockImplementation(async () => Response.json({ status: 'RESOLVED' }));
  const operator = disputeProxy(true);
  const customer = disputeProxy(false);
  const decide = (path: string) => new NextRequest(`http://localhost${path}`, {
    method: 'POST', body: '{"ignored":true}', headers: { authorization: 'Bearer fixture', 'content-type': 'application/json', 'sec-fetch-site': 'same-origin' },
  });
  const forged = (headers: Record<string, string>) => new NextRequest('http://localhost', {
    method: 'POST', body: 'x=1', headers: { authorization: 'Bearer fixture', ...headers },
  });
  for (const action of ['approve', 'reject']) {
    const response = await operator(decide(''), disputeParams(['7', 'resolution', action]));
    expect(response.status).toBe(200);
    expect(response.headers.get('cache-control')).toBe('no-store');
  }
  expect(upstream.mock.calls.map(call => call[0])).toEqual([
    expect.stringContaining('/api/v1/operations/disputes/7/resolution/approve'),
    expect.stringContaining('/api/v1/operations/disputes/7/resolution/reject'),
  ]);
  for (const [, init] of upstream.mock.calls) {
    expect(init?.method).toBe('POST');
    expect(init?.body).toBeUndefined();
    expect(new Headers(init?.headers).get('authorization')).toBe('Bearer fixture');
  }
  // Upstream refusals (self-approval, no pending proposal) reach the browser unchanged.
  upstream.mockImplementation(async () => Response.json({ message: 'A different operator must approve this resolution' }, { status: 403 }));
  const refused = await operator(decide(''), disputeParams(['7', 'resolution', 'approve']));
  expect(refused.status).toBe(403);
  expect(await refused.json()).toEqual({ message: 'A different operator must approve this resolution' });
  const calls = upstream.mock.calls.length;
  // A cross-site form post is refused before anything is forwarded, and so is a post that
  // is not JSON even when the browser sends no Sec-Fetch-Site (older browsers).
  const before = upstream.mock.calls.length;
  for (const site of ['cross-site', 'same-site', 'none']) {
    const form = forged({ 'content-type': 'application/x-www-form-urlencoded', 'sec-fetch-site': site });
    expect((await operator(form, disputeParams(['7', 'resolution', 'approve']))).status).toBe(403);
  }
  const crossSiteJson = forged({ 'content-type': 'application/json', 'sec-fetch-site': 'cross-site' });
  expect((await operator(crossSiteJson, disputeParams(['7', 'resolution', 'reject']))).status).toBe(403);
  const plainForm = forged({ 'content-type': 'application/x-www-form-urlencoded' });
  expect((await operator(plainForm, disputeParams(['7', 'resolution', 'approve']))).status).toBe(415);
  expect(upstream.mock.calls).toHaveLength(before);
  // Customers cannot reach the decision routes, and malformed paths are not proxied.
  for (const [proxy, path] of [
    [customer, ['7', 'resolution', 'approve']],
    [operator, ['7', 'resolution', 'withdraw']],
    [operator, ['7', 'resolution']],
    [operator, ['x', 'resolution', 'approve']],
    [operator, ['7', 'resolution', 'approve', 'extra']],
  ] as const) {
    expect((await proxy(decide(''), disputeParams([...path]))).status).toBe(404);
  }
  await expect(operator(new NextRequest('http://localhost', { method: 'GET' }), disputeParams(['7', 'resolution', 'approve']))).resolves.toHaveProperty('status', 404);
  expect(upstream.mock.calls).toHaveLength(calls);
});

test('a customer can withdraw an open dispute and a cross-site post is refused', async () => {
  const upstream = jest.spyOn(globalThis, 'fetch').mockImplementation(async () => Response.json({ status: 'WITHDRAWN' }));
  const customer = disputeProxy(false);
  const operator = disputeProxy(true);
  const withdraw = new NextRequest('http://localhost', {
    method: 'POST',
    body: '{}',
    headers: { authorization: 'Bearer fixture', 'content-type': 'application/json', 'sec-fetch-site': 'same-origin' },
  });
  const response = await customer(withdraw, disputeParams(['7', 'withdraw']));
  expect(response.status).toBe(200);
  expect(upstream.mock.calls[0][0]).toContain('/api/v1/disputes/7/withdraw');
  expect(upstream.mock.calls[0][1]?.method).toBe('POST');
  expect(upstream.mock.calls[0][1]?.body).toBeUndefined();
  const forged = new NextRequest('http://localhost', {
    method: 'POST',
    body: 'x=1',
    headers: { authorization: 'Bearer fixture', 'content-type': 'application/json', 'sec-fetch-site': 'cross-site' },
  });
  expect((await customer(forged, disputeParams(['7', 'withdraw']))).status).toBe(403);
  expect((await operator(withdraw, disputeParams(['7', 'withdraw']))).status).toBe(404);
  expect(upstream).toHaveBeenCalledTimes(1);
});

test('session cookies remain HttpOnly and use Secure when served behind HTTPS', () => {
  expect(sessionCookieOptions(new NextRequest('http://localhost'))).toEqual({
    httpOnly: true, sameSite: 'lax', secure: false, path: '/',
  });
  expect(sessionCookieOptions(new NextRequest('http://localhost', {
    headers: { 'x-forwarded-proto': 'https' },
  })).secure).toBe(true);
});
