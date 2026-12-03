// Thin wrapper over k6/http. It tags every request with `op` (the logical operation the
// thresholds select on) and `name` (the URL template, so ids never become tag values), and
// counts gateway throttling separately so a rate-limited run cannot pass as a capacity run.
import http from 'k6/http';
import type { Params, RefinedResponse, ResponseType } from 'k6/http';
import { sleep } from 'k6';
import { config } from './config.ts';
import { rateLimited } from './metrics.ts';

export type Res = RefinedResponse<ResponseType | undefined>;

export interface CallOptions {
  token?: string;
  body?: unknown;
  headers?: Record<string, string>;
  /** Threshold selector: read, movement_submit, movement_poll, statement_create, ... */
  op: string;
  /** URL template used as the `name` tag, e.g. "GET /api/v1/accounts/{id}/balance". */
  name: string;
  /**
   * Statuses that are the intended outcome of this request (409 for an idempotency conflict,
   * 404 for an unknown id). Anything else counts toward http_req_failed. When omitted the k6
   * default applies: 2xx and 3xx are fine.
   */
  expect?: number[];
  /** Minimum gap since this VU's previous request. Only for VUs that own a user exclusively. */
  paceMs?: number;
  /** Request timeout (k6 default 60s). */
  timeout?: string;
}

let lastRequestAt = 0;

function pace(ms: number): void {
  if (ms <= 0) return;
  const wait = ms - (Date.now() - lastRequestAt);
  if (wait > 0) sleep(wait / 1000);
}

export function call(method: 'GET' | 'POST', path: string, options: CallOptions): Res {
  const headers: Record<string, string> = { Accept: 'application/json', ...options.headers };
  if (options.token) headers.Authorization = `Bearer ${options.token}`;
  let payload: string | undefined;
  if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    payload = JSON.stringify(options.body);
  }
  pace(options.paceMs ?? 0);
  const params: Params = { headers, tags: { op: options.op, name: options.name } };
  if (options.timeout) params.timeout = options.timeout;
  // Never set responseCallback to undefined: k6 then stops emitting http_req_failed for the
  // request, which would silently blind the http_req_failed threshold.
  if (options.expect) params.responseCallback = http.expectedStatuses(...options.expect);
  const response = http.request(method, `${config.baseUrl}${path}`, payload, params);
  lastRequestAt = Date.now();
  if (response.status === 429) rateLimited.add(1, { op: options.op });
  return response;
}

export function get(path: string, options: CallOptions): Res {
  return call('GET', path, options);
}

export function post(path: string, options: CallOptions): Res {
  return call('POST', path, options);
}

/** Parsed JSON body, or null when the body is empty or not JSON. */
export function json<T>(response: Res): T | null {
  try {
    return response.json() as T;
  } catch (_) {
    return null;
  }
}

const RETRYABLE = new Set([0, 429, 502, 503, 504]);

/**
 * For setup() and teardown() only: retries transient failures (throttling, gateway 5xx,
 * connection errors) so provisioning and the final reconciliation are not flaky. Measured
 * load traffic never uses this, because retrying would hide exactly what we are measuring.
 */
export function callWithRetry(method: 'GET' | 'POST', path: string, options: CallOptions, attempts = 4): Res {
  let response = call(method, path, options);
  for (let attempt = 1; attempt < attempts && RETRYABLE.has(response.status); attempt++) {
    sleep(0.5 * attempt);
    response = call(method, path, options);
  }
  return response;
}

export function describe(response: Res): string {
  const body = typeof response.body === 'string' ? response.body.slice(0, 200) : '';
  return `${response.request.method} ${response.request.url} -> ${response.status} ${body}`;
}
