import { NextRequest, NextResponse } from 'next/server';
import { withTraceparent } from '@/lib/api/trace-proxy';

const gateway = process.env.API_GATEWAY_URL || 'http://localhost:8080';
const aiService = process.env.AI_SERVICE_URL || 'http://banking-ai:8080';
const bodyLimit = 8192;

export const mandateIdPattern =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export const workflowIdPattern = /^agent-pay-u[0-9]+-[0-9a-zA-Z-]{1,80}$/;
export const incidentIdPattern = /^[A-Za-z0-9_.:-]{1,200}$/;
export const transactionIdPattern = /^[1-9][0-9]{0,18}$/;

export type Upstream = 'gateway' | 'ai-service';

export function notFound() {
  return NextResponse.json({ code: 'NOT_FOUND' }, { status: 404 });
}

async function readBody(request: NextRequest): Promise<Uint8Array | null> {
  const reader = request.body?.getReader();
  if (!reader) return new Uint8Array(0);
  const buffer = new Uint8Array(bodyLimit);
  let length = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return buffer.subarray(0, length);
    if (length + value.byteLength > bodyLimit) {
      void reader.cancel().catch(() => undefined);
      return null;
    }
    buffer.set(value, length);
    length += value.byteLength;
  }
}

/**
 * Forwards one fixed upstream path with the caller's bearer token (the proxy copies the
 * HttpOnly session cookie into Authorization). The upstream status and body pass through
 * unchanged so problem+json codes reach the page. Only the path the route handler built from
 * validated segments is ever requested.
 */
export async function forwardAgentRequest(
  request: NextRequest,
  upstream: Upstream,
  path: string,
  search = '',
): Promise<NextResponse> {
  const authorization = request.headers.get('authorization');
  if (!authorization) {
    return NextResponse.json({ code: 'UNAUTHENTICATED' }, { status: 401 });
  }
  const headers = new Headers({ authorization });
  const proxy = withTraceparent(request, headers, `proxy ${path}`);
  try {
    let body: Uint8Array<ArrayBuffer> | undefined;
    if (request.method === 'POST') {
      const key = request.headers.get('idempotency-key');
      if (key) headers.set('idempotency-key', key);
      const read = await readBody(request);
      if (read === null) {
        proxy.end(413);
        return NextResponse.json(
          { code: 'PAYLOAD_TOO_LARGE' },
          { status: 413 },
        );
      }
      if (read.byteLength > 0) {
        headers.set('content-type', 'application/json');
        body = new Uint8Array(read);
      }
    }
    const response = await fetch(
      (upstream === 'gateway' ? gateway : aiService) + path + search,
      {
        method: request.method,
        headers,
        body,
        redirect: 'manual',
        cache: 'no-store',
        signal: AbortSignal.timeout(15000),
      },
    );
    proxy.end(response.status);
    const output = new Headers({ 'cache-control': 'no-store' });
    proxy.expose(output);
    const contentType = response.headers.get('content-type');
    if (contentType) output.set('content-type', contentType);
    return new NextResponse(response.body, {
      status: response.status,
      headers: output,
    });
  } catch (error) {
    proxy.end(undefined, error);
    return NextResponse.json({ code: 'UPSTREAM_UNAVAILABLE' }, { status: 502 });
  }
}
