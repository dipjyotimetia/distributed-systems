import { bankingRequest } from './banking-request';

// Shapes from contracts/openapi/openbanking.yaml.
export type Scope =
  | 'bank:accounts.basic:read'
  | 'bank:accounts.balances:read'
  | 'bank:transactions:read';

export type Recipient = { clientId: string; name: string };

export type Consent = {
  id: string;
  recipient: Recipient;
  scopes: Scope[];
  accountIds: number[];
  status: 'ACTIVE' | 'REVOKED' | 'EXPIRED';
  createdAt: string;
  expiresAt: string;
  revokedAt?: string;
};

export type DataAccess = {
  endpoint: string;
  accountId?: number;
  outcome: 'GRANTED' | 'DENIED';
  reason?: string;
  statusCode: number;
  accessedAt: string;
};

export type ConsentRequest = {
  recipientClientId: string;
  scopes: Scope[];
  accountIds: number[];
  sharingDuration: number;
};

const base = '/api/v1/openbanking';

export const DataSharingAPI = {
  recipients: () =>
    bankingRequest<{ recipients: Recipient[] }>(`${base}/recipients`, {
      fallback: 'The list of apps could not be loaded.',
    }).then(body => body.recipients),
  consents: () =>
    bankingRequest<{ consents: Consent[] }>(`${base}/consents`, {
      fallback: 'Your data sharing could not be loaded.',
    }).then(body => body.consents),
  share: (request: ConsentRequest) =>
    bankingRequest<Consent>(`${base}/consents`, {
      method: 'POST',
      body: request,
      fallback: 'We couldn’t start sharing. Please try again.',
    }),
  stop: (id: string) =>
    bankingRequest<Consent>(`${base}/consents/${id}/revoke`, {
      method: 'POST',
      body: {},
      fallback: 'We couldn’t stop sharing. Please try again.',
    }),
  accesses: (id: string) =>
    bankingRequest<{ accesses: DataAccess[] }>(
      `${base}/consents/${id}/data-access`,
      { fallback: 'The access history could not be loaded.' },
    ).then(body => body.accesses),
};

/** What each scope means to a customer, in the words the consent screen uses. */
export const scopeLabels: Record<Scope, { title: string; detail: string }> = {
  'bank:accounts.basic:read': {
    title: 'Account name and type',
    detail: 'Account name, type and masked number',
  },
  'bank:accounts.balances:read': {
    title: 'Balances',
    detail: 'Current and available balance',
  },
  'bank:transactions:read': {
    title: 'Transactions',
    detail: 'Amounts, dates, descriptions and who you paid',
  },
};

/** The kind of data behind the endpoint a recipient called. */
export function accessLabel(endpoint: string) {
  if (endpoint.includes('/transactions')) return 'Transactions';
  if (endpoint.includes('/balance')) return 'Balances';
  return 'Account details';
}
