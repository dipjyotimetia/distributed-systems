/** @jest-environment node */

import { NextRequest } from 'next/server';
import {
  GET as listMandates,
  POST as createMandate,
} from '@/app/api/v1/transactions/mandates/route';
import { POST as revokeMandate } from '@/app/api/v1/transactions/mandates/[mandateId]/revoke/route';
import { GET as mandatePayments } from '@/app/api/v1/transactions/mandates/[mandateId]/payments/route';
import {
  GET as adminGet,
  POST as adminPost,
} from '@/app/api/v1/transactions/admin/[id]/[action]/route';
import { GET as listHeld } from '@/app/api/v1/transactions/admin/held/route';
import { GET as listAgentPayments } from '@/app/api/v1/agent/payments/route';
import { POST as agentDecision } from '@/app/api/v1/agent/payments/[workflowId]/[action]/route';
import { GET as listIncidents } from '@/app/api/v1/ops/incidents/route';
import { GET as getIncident } from '@/app/api/v1/ops/incidents/[incidentId]/route';

const mandateId = '5c11a3a3-f4ac-4d53-b582-abee1faee09b';
const workflowId = 'agent-pay-u7-5c11a3a3-f4ac-4d53-b582-abee1faee09b';
const auth = { authorization: 'Bearer fixture' };

afterEach(() => jest.restoreAllMocks());

const params = <T extends object>(value: T) => ({
  params: Promise.resolve(value),
});
const sent = (upstream: jest.SpyInstance, call = 0) => ({
  url: String(upstream.mock.calls[call][0]),
  init: upstream.mock.calls[call][1] as RequestInit,
  headers: new Headers((upstream.mock.calls[call][1] as RequestInit).headers),
});

test('mandate reads need a token and forward it to the gateway', async () => {
  const upstream = jest
    .spyOn(globalThis, 'fetch')
    .mockResolvedValue(Response.json([{ id: mandateId }]));
  expect(
    (
      await listMandates(
        new NextRequest('http://localhost/api/v1/transactions/mandates'),
      )
    ).status,
  ).toBe(401);
  expect(upstream).not.toHaveBeenCalled();

  const response = await listMandates(
    new NextRequest('http://localhost/api/v1/transactions/mandates', {
      headers: auth,
    }),
  );
  expect(response.status).toBe(200);
  expect(response.headers.get('cache-control')).toBe('no-store');
  const call = sent(upstream);
  expect(call.url).toMatch(/\/api\/v1\/transactions\/mandates$/);
  expect(call.headers.get('authorization')).toBe('Bearer fixture');
  expect(call.headers.get('traceparent')).toMatch(/^00-/);
});

test('mandate creation passes the JSON body and a problem+json rejection through', async () => {
  const problem = { code: 'MANDATE_TAMPERED', detail: 'no' };
  const upstream = jest.spyOn(globalThis, 'fetch').mockResolvedValue(
    new Response(JSON.stringify(problem), {
      status: 422,
      headers: { 'content-type': 'application/problem+json' },
    }),
  );
  const response = await createMandate(
    new NextRequest('http://localhost/x', {
      method: 'POST',
      body: '{"purpose":"rent"}',
      headers: { ...auth, 'content-type': 'application/json' },
    }),
  );
  expect(response.status).toBe(422);
  expect(response.headers.get('content-type')).toBe('application/problem+json');
  expect(await response.json()).toEqual(problem);
  expect(sent(upstream).init.method).toBe('POST');
  expect(new TextDecoder().decode(sent(upstream).init.body as Uint8Array)).toBe(
    '{"purpose":"rent"}',
  );
});

test('oversized bodies are refused before reaching the gateway', async () => {
  const upstream = jest.spyOn(globalThis, 'fetch');
  const response = await createMandate(
    new NextRequest('http://localhost/x', {
      method: 'POST',
      body: 'x'.repeat(9000),
      headers: { ...auth, 'content-type': 'application/json' },
    }),
  );
  expect(response.status).toBe(413);
  expect(upstream).not.toHaveBeenCalled();
});

test('revoke and payment history validate the mandate id and use the gateway', async () => {
  const upstream = jest
    .spyOn(globalThis, 'fetch')
    .mockImplementation(async () => Response.json({}));
  const request = (method: string) =>
    new NextRequest('http://localhost/x', { method, headers: auth });
  expect(
    (await revokeMandate(request('POST'), params({ mandateId: 'nope' })))
      .status,
  ).toBe(404);
  expect(
    (await revokeMandate(request('POST'), params({ mandateId }))).status,
  ).toBe(200);
  expect(sent(upstream).url).toMatch(
    new RegExp(`/api/v1/transactions/mandates/${mandateId}/revoke$`),
  );
  expect(sent(upstream).init.body).toBeUndefined();
  expect(
    (await mandatePayments(request('GET'), params({ mandateId }))).status,
  ).toBe(200);
  expect(sent(upstream, 1).url).toMatch(/\/payments$/);
  expect(upstream).toHaveBeenCalledTimes(2);
});

test('held transfer admin route only exposes review reads and the two decisions', async () => {
  const upstream = jest
    .spyOn(globalThis, 'fetch')
    .mockImplementation(async () => new Response(null, { status: 404 }));
  const request = (method: string) =>
    new NextRequest('http://localhost/x', { method, headers: auth });
  expect(
    (await adminGet(request('GET'), params({ id: '12', action: 'ai-review' })))
      .status,
  ).toBe(404);
  expect(sent(upstream).url).toMatch(
    /\/api\/v1\/transactions\/admin\/12\/ai-review$/,
  );
  expect(
    (await adminGet(request('GET'), params({ id: '12', action: 'release' })))
      .status,
  ).toBe(404);
  expect(
    (
      await adminPost(
        request('POST'),
        params({ id: '12', action: 'ai-review' }),
      )
    ).status,
  ).toBe(404);
  expect(
    (await adminPost(request('POST'), params({ id: 'abc', action: 'release' })))
      .status,
  ).toBe(404);
  expect(upstream).toHaveBeenCalledTimes(1);
  await adminPost(request('POST'), params({ id: '12', action: 'release' }));
  expect(sent(upstream, 1).url).toMatch(/\/admin\/12\/release$/);
});

test('held transfer listing forwards only well-formed paging to the gateway', async () => {
  const upstream = jest
    .spyOn(globalThis, 'fetch')
    .mockImplementation(async () => Response.json({ items: [] }));
  const get = (query: string, headers: HeadersInit = auth) =>
    listHeld(
      new NextRequest(
        `http://localhost/api/v1/transactions/admin/held${query}`,
        {
          headers,
        },
      ),
    );
  expect((await get('', {})).status).toBe(401);
  expect(upstream).not.toHaveBeenCalled();
  expect((await get('')).status).toBe(200);
  expect(sent(upstream).url).toMatch(/\/api\/v1\/transactions\/admin\/held$/);
  await get('?limit=20&beforeId=99');
  expect(sent(upstream, 1).url).toMatch(/\/admin\/held\?limit=20&beforeId=99$/);
  await get('?limit=abc&beforeId=../../x');
  expect(sent(upstream, 2).url).toMatch(/\/admin\/held$/);
});

test('agent payment routes call ai-service with the caller token', async () => {
  const upstream = jest
    .spyOn(globalThis, 'fetch')
    .mockImplementation(async () =>
      Response.json({ status: 'EXECUTED' }, { status: 202 }),
    );
  expect(
    (
      await listAgentPayments(
        new NextRequest('http://localhost/x', { headers: auth }),
      )
    ).status,
  ).toBe(202);
  expect(sent(upstream).url).toMatch(/\/api\/v1\/agent\/payments$/);
  expect(sent(upstream).url).not.toContain('/api/v1/transactions');
  expect(sent(upstream).headers.get('authorization')).toBe('Bearer fixture');

  const post = (id: string, action: string) =>
    agentDecision(
      new NextRequest('http://localhost/x', { method: 'POST', headers: auth }),
      params({ workflowId: id, action }),
    );
  expect((await post(workflowId, 'confirm')).status).toBe(202);
  expect(sent(upstream, 1).url).toMatch(
    new RegExp(`/api/v1/agent/payments/${workflowId}/confirm$`),
  );
  expect((await post(workflowId, 'delete')).status).toBe(404);
  expect((await post('../etc', 'confirm')).status).toBe(404);
  expect(upstream).toHaveBeenCalledTimes(2);
});

test('agent payment conflicts and outages are reported to the page', async () => {
  jest
    .spyOn(globalThis, 'fetch')
    .mockResolvedValueOnce(
      Response.json({ detail: 'not awaiting' }, { status: 409 }),
    )
    .mockRejectedValueOnce(new Error('offline'));
  const post = () =>
    agentDecision(
      new NextRequest('http://localhost/x', { method: 'POST', headers: auth }),
      params({ workflowId, action: 'reject' }),
    );
  const conflict = await post();
  expect(conflict.status).toBe(409);
  expect(await conflict.json()).toEqual({ detail: 'not awaiting' });
  const outage = await post();
  expect(outage.status).toBe(502);
  expect(await outage.json()).toEqual({ code: 'UPSTREAM_UNAVAILABLE' });
});

test('incident routes forward admin tokens and a forbidden answer unchanged', async () => {
  const upstream = jest
    .spyOn(globalThis, 'fetch')
    .mockResolvedValueOnce(
      Response.json({ detail: 'ADMIN role required' }, { status: 403 }),
    )
    .mockResolvedValueOnce(Response.json({ incidentId: 'ops-incident-ab-1' }));
  const list = await listIncidents(
    new NextRequest('http://localhost/api/v1/ops/incidents?limit=10', {
      headers: auth,
    }),
  );
  expect(list.status).toBe(403);
  expect(sent(upstream).url).toMatch(/\/api\/v1\/ops\/incidents\?limit=10$/);
  expect(sent(upstream).headers.get('authorization')).toBe('Bearer fixture');
  const one = await getIncident(
    new NextRequest('http://localhost/x', { headers: auth }),
    params({ incidentId: 'ops-incident-ab-1' }),
  );
  expect(one.status).toBe(200);
  expect(
    (
      await getIncident(
        new NextRequest('http://localhost/x', { headers: auth }),
        params({ incidentId: 'a/b' }),
      )
    ).status,
  ).toBe(404);
});
