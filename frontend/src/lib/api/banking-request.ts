import { apiFetch } from './fetch';

/** A refusal from a banking API, with the problem code and the form field it is about, if any. */
export class BankingError extends Error {
  constructor(
    message: string,
    readonly status?: number,
    readonly code?: string,
    readonly field?: string,
  ) {
    super(message);
    this.name = 'BankingError';
  }

  /**
   * True when the server refused the request, so nothing happened. A lost connection, a gateway
   * error, an ended session or a conflict leaves the outcome open.
   */
  get refused() {
    return (
      this.status !== undefined &&
      this.status >= 400 &&
      this.status < 500 &&
      ![401, 408, 409, 429].includes(this.status)
    );
  }
}

/** Calls a relative banking route and returns its JSON, or throws a BankingError. */
export async function bankingRequest<T>(
  path: string,
  options: {
    method?: 'GET' | 'POST' | 'PATCH' | 'DELETE';
    body?: unknown;
    idempotencyKey?: string;
    fallback: string;
  },
): Promise<T> {
  const headers: Record<string, string> = {};
  if (options.body !== undefined) headers['content-type'] = 'application/json';
  if (options.idempotencyKey)
    headers['idempotency-key'] = options.idempotencyKey;
  let response: Response;
  try {
    response = await apiFetch(path, {
      method: options.method ?? 'GET',
      cache: 'no-store',
      headers,
      body:
        options.body === undefined ? undefined : JSON.stringify(options.body),
    });
  } catch {
    throw new BankingError(options.fallback);
  }
  if (response.status === 204) return undefined as T;
  const body = await response.json().catch(() => undefined);
  if (!response.ok) {
    throw new BankingError(
      body?.detail || body?.message || options.fallback,
      response.status,
      body?.code,
      body?.field,
    );
  }
  if (body === undefined) throw new BankingError(options.fallback);
  return body as T;
}
