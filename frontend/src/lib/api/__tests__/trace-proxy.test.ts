/** @jest-environment node */

import { NextRequest } from 'next/server';
import { withTraceparent, createTraceParent, traceIdFrom, TRACE_ID_HEADER } from '../trace-proxy';

test('createTraceParent returns a valid W3C header', () => {
  expect(createTraceParent()).toMatch(/^00-[a-f0-9]{32}-[a-f0-9]{16}-01$/);
});

test('withTraceparent continues inbound context or mints a new one', () => {
  const inbound = createTraceParent();
  const headers: Record<string, string> = {};
  const proxy = withTraceparent(
    new NextRequest('http://localhost/api/v1/accounts', {
      headers: { traceparent: inbound },
    }),
    headers,
    'test.proxy',
  );
  expect(headers.traceparent).toMatch(/^00-[a-f0-9]{32}-[a-f0-9]{16}-01$/);
  // Without a real TracerProvider, inject falls back to the inbound header.
  expect(headers.traceparent).toBe(inbound);
  proxy.end(200);
});

test('withTraceparent mints a header when none is inbound', () => {
  const headers = new Headers();
  const proxy = withTraceparent(new NextRequest('http://localhost/api/v1/x'), headers);
  expect(headers.get('traceparent')).toMatch(/^00-[a-f0-9]{32}-[a-f0-9]{16}-01$/);
  proxy.end(200);
});

test('traceIdFrom accepts only a valid, non-zero W3C trace id', () => {
  expect(traceIdFrom('00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01')).toBe(
    '4bf92f3577b34da6a3ce929d0e0e4736',
  );
  expect(traceIdFrom('00-00000000000000000000000000000000-00f067aa0ba902b7-01')).toBeNull();
  expect(traceIdFrom('trace')).toBeNull();
  expect(traceIdFrom(null)).toBeNull();
});

test('expose puts the upstream trace id on the response headers', () => {
  const inbound = '00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01';
  const proxy = withTraceparent(
    new NextRequest('http://localhost/api/v1/movements', { headers: { traceparent: inbound } }),
    new Headers(),
  );
  const response = new Headers();
  proxy.expose(response);
  expect(proxy.traceId).toBe('4bf92f3577b34da6a3ce929d0e0e4736');
  expect(response.get(TRACE_ID_HEADER)).toBe('4bf92f3577b34da6a3ce929d0e0e4736');
  proxy.end(200);
});
