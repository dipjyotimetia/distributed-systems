/**
 * Browser-side helpers for the trace id the server proxies return in `x-trace-id`.
 * The id names the distributed trace the request joined, so a page can link to it in Jaeger.
 */
export const TRACE_ID_RESPONSE_HEADER = 'x-trace-id';

const DEFAULT_JAEGER_URL = 'http://localhost:16686';

/** Reads a well-formed trace id from a proxy response, or undefined. */
export function traceIdOf(response: Pick<Response, 'headers'> | undefined | null): string | undefined {
  const value = response?.headers?.get(TRACE_ID_RESPONSE_HEADER)?.trim().toLowerCase();
  return value && /^[0-9a-f]{32}$/.test(value) ? value : undefined;
}

/** Jaeger UI base URL. Public and non-secret; inlined at build time. */
export function jaegerBaseUrl(): string {
  const configured = process.env.NEXT_PUBLIC_JAEGER_URL?.trim();
  return (configured || DEFAULT_JAEGER_URL).replace(/\/+$/, '');
}

export function jaegerTraceUrl(traceId: string): string {
  return `${jaegerBaseUrl()}/trace/${encodeURIComponent(traceId)}`;
}
