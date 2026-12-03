import type {
  HeldAiReview,
  HeldReviewContext,
  HeldTransferList,
  HeldTransferListItem,
  Mandate,
  MandatePayment,
} from '@/gen/openapi/transactions/src';
import { apiFetch } from '@/lib/api/fetch';

export type {
  HeldAiReview,
  HeldReviewContext,
  HeldTransferList,
  HeldTransferListItem,
  Mandate,
  MandatePayment,
};

/** Mirrors `AgentPaymentStatus` in contracts/openapi/ai.yaml. */
export type AgentPaymentStatusName =
  | 'SUBMITTED'
  | 'CHECKING'
  | 'AWAITING_CONFIRMATION'
  | 'EXECUTING'
  | 'EXECUTED'
  | 'HELD'
  | 'REFUSED'
  | 'REJECTED_BY_CUSTOMER'
  | 'EXPIRED'
  | 'FAILED';

export interface AgentPayment {
  workflowId: string;
  status: AgentPaymentStatusName;
  mandateId?: string;
  toAccountId?: number;
  amount?: string;
  currency?: string;
  description?: string | null;
  reason?: string | null;
  transactionId?: number | null;
  createdAt?: string;
}

export interface IncidentEvidence {
  source: 'prometheus' | 'jaeger' | 'loki';
  title: string;
  detail: string;
  link?: string;
}

export interface IncidentBrief {
  incidentId: string;
  alertName: string;
  severity: string;
  service: string;
  startsAt: string;
  summary: string;
  likelyCause: string;
  evidence: IncidentEvidence[];
  suggestedRunbook: string[];
  generatedAt: string;
}

export interface OpsIncident {
  incidentId: string;
  status: string;
  startedAt?: string | null;
  alertName?: string | null;
  severity?: string | null;
  service?: string | null;
  brief?: IncidentBrief | null;
}

export class ApiProblem extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly code?: string,
  ) {
    super(message);
  }
}

const pendingStatuses: AgentPaymentStatusName[] = ['AWAITING_CONFIRMATION'];

export const isAwaitingConfirmation = (payment: AgentPayment) =>
  pendingStatuses.includes(payment.status);

/** Pending approvals first, then newest first. */
export function sortPayments(payments: AgentPayment[]): AgentPayment[] {
  return [...payments].sort((a, b) => {
    const pending =
      Number(isAwaitingConfirmation(b)) - Number(isAwaitingConfirmation(a));
    if (pending !== 0) return pending;
    return (b.createdAt ?? '').localeCompare(a.createdAt ?? '');
  });
}

const reasons: Record<string, string> = {
  MANDATE_NOT_FOUND: 'The mandate was not found',
  MANDATE_TAMPERED: 'The mandate failed its integrity check',
  MANDATE_EXPIRED: 'The mandate has expired',
  MANDATE_INACTIVE: 'The mandate is no longer active',
  MANDATE_PAYEE_NOT_ALLOWED: 'The payee is not allowed by the mandate',
  MANDATE_CURRENCY_MISMATCH: 'The currency does not match the mandate',
  MANDATE_AMOUNT_EXCEEDED: 'The amount is above the per-payment limit',
  MANDATE_TOTAL_EXCEEDED: 'The payment would exceed the mandate total',
  MANDATE_USES_EXHAUSTED: 'The mandate has no uses left',
  MANDATE_STEP_UP_REQUIRED: 'This payment needs your confirmation',
  MANDATE_CONFIRMATION_INVALID: 'The confirmation was not valid',
  CONFIRMATION_TIMEOUT: 'No confirmation arrived in time',
  CUSTOMER_REJECTED: 'You declined this payment',
};

/** Turns a refusal code into a sentence; unknown codes become lower-case words. */
export function humanizeReason(code?: string | null): string {
  if (!code) return '';
  if (reasons[code]) return reasons[code];
  const words = code.toLowerCase().replaceAll('_', ' ');
  return words.charAt(0).toUpperCase() + words.slice(1);
}

async function problem(response: Response): Promise<ApiProblem> {
  let code: string | undefined;
  let message = '';
  try {
    const body = (await response.json()) as {
      code?: string;
      message?: string;
      detail?: string;
      title?: string;
    };
    code = body.code;
    message = body.detail || body.message || body.title || '';
  } catch {
    // Not JSON: fall through to the generic text.
  }
  const text =
    humanizeKnownCode(code) ||
    message ||
    `The request failed (HTTP ${response.status}).`;
  return new ApiProblem(text, response.status, code);
}

function humanizeKnownCode(code?: string) {
  return code && reasons[code] ? reasons[code] : '';
}

export async function requestJson<T>(
  url: string,
  init?: RequestInit,
): Promise<T> {
  const response = await apiFetch(url, { cache: 'no-store', ...init });
  if (!response.ok) throw await problem(response);
  return (await response.json()) as T;
}

const jsonPost = (body?: unknown): RequestInit => ({
  method: 'POST',
  ...(body !== undefined && {
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  }),
});

export const agentApi = {
  listPayments: (signal?: AbortSignal) =>
    requestJson<AgentPayment[]>('/api/v1/agent/payments', { signal }),
  confirm: (workflowId: string) =>
    requestJson<AgentPayment>(
      `/api/v1/agent/payments/${encodeURIComponent(workflowId)}/confirm`,
      jsonPost(),
    ),
  reject: (workflowId: string) =>
    requestJson<AgentPayment>(
      `/api/v1/agent/payments/${encodeURIComponent(workflowId)}/reject`,
      jsonPost(),
    ),
  listMandates: (signal?: AbortSignal) =>
    requestJson<Mandate[]>('/api/v1/transactions/mandates', { signal }),
  createMandate: (body: unknown) =>
    requestJson<Mandate>('/api/v1/transactions/mandates', jsonPost(body)),
  revokeMandate: (id: string) =>
    requestJson<Mandate>(
      `/api/v1/transactions/mandates/${encodeURIComponent(id)}/revoke`,
      jsonPost(),
    ),
  mandatePayments: (id: string, signal?: AbortSignal) =>
    requestJson<MandatePayment[]>(
      `/api/v1/transactions/mandates/${encodeURIComponent(id)}/payments`,
      { signal },
    ),
  incidents: (signal?: AbortSignal) =>
    requestJson<OpsIncident[]>('/api/v1/ops/incidents', { signal }),
  incident: (id: string, signal?: AbortSignal) =>
    requestJson<OpsIncident>(
      `/api/v1/ops/incidents/${encodeURIComponent(id)}`,
      { signal },
    ),
  heldTransfers: (beforeId?: number, signal?: AbortSignal) =>
    requestJson<HeldTransferList>(
      `/api/v1/transactions/admin/held${beforeId ? `?beforeId=${beforeId}` : ''}`,
      { signal },
    ),
  heldContext: (id: number) =>
    requestJson<HeldReviewContext>(
      `/api/v1/transactions/admin/${id}/review-context`,
    ),
  /** Resolves to null when no AI review exists yet (404). */
  async heldAiReview(id: number): Promise<HeldAiReview | null> {
    try {
      return await requestJson<HeldAiReview>(
        `/api/v1/transactions/admin/${id}/ai-review`,
      );
    } catch (error) {
      if (error instanceof ApiProblem && error.status === 404) return null;
      throw error;
    }
  },
  releaseHeld: (id: number) =>
    requestJson<unknown>(
      `/api/v1/transactions/admin/${id}/release`,
      jsonPost(),
    ),
  rejectHeld: (id: number) =>
    requestJson<unknown>(`/api/v1/transactions/admin/${id}/reject`, jsonPost()),
};
