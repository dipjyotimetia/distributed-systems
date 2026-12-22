import { fireEvent, render, screen } from '@testing-library/react';
import type { ReactNode } from 'react';
import DataSharing from '../DataSharing';
import { AccountsAPI } from '@/lib/api/accounts';

jest.mock(
  '@/components/auth/ProtectedRoute',
  () =>
    ({ children }: { children: ReactNode }) =>
      children,
);
jest.mock(
  '@/components/layout/AuthenticatedLayout',
  () =>
    ({ children }: { children: ReactNode }) =>
      children,
);
jest.mock('@/lib/api/accounts', () => ({
  AccountsAPI: { getAccounts: jest.fn() },
}));

const consent = {
  id: '597a4c24-019f-4ed6-884f-bf7cf8486f65',
  recipient: { clientId: 'rcp_1', name: 'Budget Buddy' },
  scopes: ['bank:accounts.basic:read', 'bank:transactions:read'],
  accountIds: [11],
  status: 'ACTIVE',
  createdAt: '2026-12-01T00:00:00Z',
  expiresAt: '2027-03-01T00:00:00Z',
};
const originalFetch = global.fetch;
const answers = new Map<string, unknown>();
const fetchMock = jest.fn(async (path: string, init?: RequestInit) => ({
  ok: true,
  status: 200,
  json: async () => answers.get(`${init?.method} ${path}`),
}));

beforeEach(() => {
  fetchMock.mockClear();
  global.fetch = fetchMock as unknown as typeof fetch;
  jest.mocked(AccountsAPI.getAccounts).mockResolvedValue({
    success: true,
    data: [{ id: 11, accountNumber: '100000111', accountType: 'CHECKING' }],
  } as Awaited<ReturnType<typeof AccountsAPI.getAccounts>>);
  answers.set('GET /api/v1/openbanking/recipients', {
    recipients: [consent.recipient],
  });
});
afterAll(() => {
  global.fetch = originalFetch;
});

it('shares only what the customer picks, plus the account it belongs to', async () => {
  answers.set('GET /api/v1/openbanking/consents', { consents: [] });
  answers.set('POST /api/v1/openbanking/consents', consent);
  render(<DataSharing />);
  fireEvent.click(
    await screen.findByRole('button', { name: 'Share with an app' }),
  );
  fireEvent.click(screen.getByRole('button', { name: 'Share' }));
  expect(screen.getByText('Choose who to share with.')).toBeInTheDocument();

  fireEvent.change(screen.getByLabelText('Share with'), {
    target: { value: 'rcp_1' },
  });
  fireEvent.click(screen.getByLabelText(/^Transactions/));
  expect(screen.getByLabelText(/^Account name and type/)).toBeChecked();
  fireEvent.click(screen.getByLabelText(/Everyday account/));
  fireEvent.click(
    screen.getByRole('button', { name: 'Share with Budget Buddy' }),
  );
  expect(
    await screen.findByText(/You’re now sharing with Budget Buddy/),
  ).toBeInTheDocument();
  const sent = fetchMock.mock.calls.find(call => call[1]?.method === 'POST');
  expect(JSON.parse(String(sent?.[1]?.body))).toEqual({
    recipientClientId: 'rcp_1',
    scopes: ['bank:accounts.basic:read', 'bank:transactions:read'],
    accountIds: [11],
    sharingDuration: 90 * 86_400,
  });
});

it('shows what was read and stops sharing', async () => {
  answers.set('GET /api/v1/openbanking/consents', { consents: [consent] });
  answers.set(`GET /api/v1/openbanking/consents/${consent.id}/data-access`, {
    accesses: [
      {
        endpoint: '/cds-au/v1/banking/accounts/11/transactions',
        outcome: 'GRANTED',
        statusCode: 200,
        accessedAt: '2026-12-02T00:00:00Z',
      },
    ],
  });
  answers.set(`POST /api/v1/openbanking/consents/${consent.id}/revoke`, {
    ...consent,
    status: 'REVOKED',
    revokedAt: '2026-12-22T00:00:00Z',
  });
  render(<DataSharing />);
  const history = (
    await screen.findByText('What Budget Buddy has looked at')
  ).closest('details')!;
  history.open = true;
  fireEvent(history, new Event('toggle'));
  expect(await screen.findByText('Transactions')).toBeInTheDocument();

  fireEvent.click(
    screen.getByRole('button', { name: 'Stop sharing with Budget Buddy' }),
  );
  fireEvent.click(screen.getByRole('button', { name: 'Stop now' }));
  expect(
    await screen.findByText('You’ve stopped sharing with Budget Buddy.'),
  ).toBeInTheDocument();
  expect(screen.getByText('No longer shared')).toBeInTheDocument();
});
