import { apiFetch } from '@/lib/api/fetch';
import { traceIdOf } from '@/lib/tracing';
import { Configuration, DisputesApi, ResponseError, type PendingResolution } from '@/gen/openapi/disputes/src';

export type { PendingResolution };

export interface Dispute {
  id: number;
  transferId: number;
  reason: string;
  status: 'OPEN' | 'ESCALATED' | 'RESOLVED' | 'WITHDRAWN';
  createdAt: string;
  resolution?: string;
  evidenceEnabled: boolean;
  investigationStage: 'OPERATOR_REVIEW' | 'WAITING_FOR_EVIDENCE' | 'AWAITING_APPROVAL' | 'CLOSED';
  /** Authoritative transaction amount (integer minor units of `currency`); absent on older disputes. */
  amountMinor?: number;
  currency?: string;
  /** Operators only: a resolution proposed by one operator that waits for a different one. */
  pendingResolution?: PendingResolution;
  evidenceRequest?: {
    id: string;
    prompt: string;
    deadline: string;
    closedAt?: string;
    response?: string;
  };
}

export interface DisputeQueue {
  items: Dispute[];
  hasMore: boolean;
}

export async function requestDisputes<T>(path: string, body?: object, signal?: AbortSignal, key?: string): Promise<T> {
  return (await requestDisputesTraced<T>(path, body, signal, key)).data;
}

/** Like requestDisputes, and also returns the trace id the proxy reported for the request. */
export async function requestDisputesTraced<T>(
  path: string,
  body?: object,
  signal?: AbortSignal,
  key?: string,
): Promise<{ data: T; traceId?: string }> {
  const response = await apiFetch(path, {
    method: body ? 'POST' : 'GET',
    ...(body && { headers: { 'Content-Type': 'application/json', ...(key && { 'Idempotency-Key': key }) }, body: JSON.stringify(body) }),
    cache: 'no-store',
    signal,
  });
  const payload = await response.json().catch(() => null);
  if (!response.ok) {
    throw new Error(payload?.message || 'Could not access disputes');
  }
  return { data: payload, traceId: traceIdOf(response) };
}

export type ResolutionDecision = 'approve' | 'reject';

/** A refused or failed approve/reject call. `status` is the HTTP status, or 0 when the server was unreachable. */
export class ResolutionDecisionError extends Error {
  constructor(message: string, readonly status: number) {
    super(message);
    this.name = 'ResolutionDecisionError';
  }
}

const operationsApi = new DisputesApi(new Configuration({ basePath: '', fetchApi: apiFetch }));

/**
 * Approves (a different operator) or rejects a pending resolution. The proposer's own reject
 * withdraws the proposal; the proposer's approve is refused by the server with 403.
 */
/** Closes one of the caller's open disputes. The server identifies the customer from the JWT. */
export async function withdrawDispute(id: number): Promise<Dispute> {
  try {
    const result = await operationsApi.withdrawDispute({ id }, { headers: { 'Content-Type': 'application/json' } });
    return result as unknown as Dispute;
  } catch (error) {
    if (error instanceof ResponseError) {
      const body = await error.response.json().catch(() => null) as { message?: unknown } | null;
      throw new Error(typeof body?.message === 'string' && body.message ? body.message : 'Could not withdraw the dispute');
    }
    throw new Error('Could not withdraw the dispute');
  }
}

export async function decideResolution(id: number, decision: ResolutionDecision): Promise<Dispute> {
  try {
    // The BFF only accepts JSON posts (a cross-site form cannot send this header).
    const init = { headers: { 'Content-Type': 'application/json' } };
    const result = decision === 'approve'
      ? await operationsApi.approveDisputeResolution({ id }, init)
      : await operationsApi.rejectDisputeResolution({ id }, init);
    return result as unknown as Dispute;
  } catch (error) {
    if (error instanceof ResponseError) {
      const body = await error.response.json().catch(() => null) as { message?: unknown } | null;
      throw new ResolutionDecisionError(typeof body?.message === 'string' ? body.message : '', error.response.status);
    }
    throw new ResolutionDecisionError('', 0);
  }
}

/** The message to show an operator for a failed decision. */
export function decisionErrorMessage(error: unknown, decision: ResolutionDecision): string {
  if (!(error instanceof ResolutionDecisionError) || error.status === 0) {
    return 'Could not reach the disputes service. Nothing was changed; try again.';
  }
  switch (error.status) {
    case 403:
      return /different operator/i.test(error.message)
        ? 'You proposed this resolution, so a different operator must approve it. You can withdraw it instead.'
        : 'Operations access is required to approve or reject resolutions.';
    case 404:
      return 'This dispute no longer exists.';
    case 409:
      return 'This resolution is no longer waiting for approval. Someone else may have already acted on it.';
    case 401:
      return 'Your session has expired. Sign in again to continue.';
    default:
      return `Could not ${decision === 'approve' ? 'approve' : 'reject'} the resolution. Try again.`;
  }
}

/**
 * ISO 4217 minor-unit exponents that are not 2. Intl uses CLDR, which disagrees with ISO 4217
 * for IQD, LBP, RSD, SYP, YER, LAK and MGA, and the server's amount_minor follows ISO 4217, so
 * the exponent comes from this table and only falls back to 2.
 */
const exponents: Record<string, number> = {
  ...Object.fromEntries(
    'BIF CLP DJF GNF ISK JPY KMF KRW PYG RWF UGX UYI VND VUV XAF XOF XPF'.split(' ').map(code => [code, 0]),
  ),
  ...Object.fromEntries('BHD IQD JOD KWD LYD OMR TND'.split(' ').map(code => [code, 3])),
  CLF: 4,
  UYW: 4,
  // Two decimals in ISO 4217 although CLDR formats them with none.
  ...Object.fromEntries('LAK LBP MGA RSD SYP YER'.split(' ').map(code => [code, 2])),
};

/** Formats integer minor units using the ISO 4217 exponent of the currency (JPY 0, AUD 2, KWD 3). */
export function formatMinor(minor: number, currency: string): string {
  try {
    const digits = exponents[currency] ?? 2;
    const format = new Intl.NumberFormat('en-AU', {
      style: 'currency',
      currency,
      minimumFractionDigits: digits,
      maximumFractionDigits: digits,
    });
    return format.format(minor / 10 ** digits);
  } catch {
    return `${minor} ${currency} (minor units)`;
  }
}
