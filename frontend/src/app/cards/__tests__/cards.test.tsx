import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import CardsPage from '../page';
import { AccountsAPI } from '@/lib/api/accounts';

jest.mock('@/components/auth/ProtectedRoute', () => ({ children }: { children: ReactNode }) => children);
jest.mock('@/components/layout/AuthenticatedLayout', () => ({ children }: { children: ReactNode }) => children);
jest.mock('@/lib/api/accounts', () => ({ AccountsAPI: { getAccounts: jest.fn() } }));

const fetchMock = jest.fn();
const originalFetch = global.fetch;

const getAccounts = jest.mocked(AccountsAPI.getAccounts);

beforeEach(() => {
  fetchMock.mockReset();
  global.fetch = fetchMock;
  getAccounts.mockReset();
  getAccounts.mockResolvedValue({ success: true, data: [] });
});
afterAll(() => { global.fetch = originalFetch; });

it('loads the signed-in customer cards', async () => {
  fetchMock.mockResolvedValue({
    ok: true,
    json: async () => ({ cards: [{ token: 'card-1', accountId: '4', lastFour: '1111' }] }),
  });
  render(<CardsPage />);
  expect(await screen.findByRole('button', { name: /Card ending 1111/ })).toBeInTheDocument();
  expect(screen.getByText('Account 4')).toBeInTheDocument();
  expect(fetchMock).toHaveBeenCalledWith('/api/v1/cards');
});

it('reports a card list failure', async () => {
  fetchMock.mockResolvedValue({ ok: false, json: async () => ({ message: 'Cards could not be loaded' }) });
  render(<CardsPage />);
  expect(await screen.findByRole('alert')).toHaveTextContent('Cards could not be loaded');
});

it('authorizes with a fresh idempotency key per attempt and reuses it for a retry', async () => {
  let n = 0;
  Object.defineProperty(globalThis.crypto, 'randomUUID', {
    configurable: true,
    value: () => `11111111-1111-4111-8111-00000000000${++n}`,
  });
  fetchMock.mockResolvedValueOnce({
    ok: true,
    status: 200,
    json: async () => ({ cards: [{ token: 'card-1', accountId: '4', lastFour: '1111' }] }),
  });
  render(<CardsPage />);
  fireEvent.click(await screen.findByRole('button', { name: /Card ending 1111/ }));
  expect(screen.queryByLabelText(/Idempotency key/i)).not.toBeInTheDocument();

  const authorize = () => fireEvent.click(screen.getByRole('button', { name: 'Authorise' }));
  const sentKey = (call: number) => JSON.parse(fetchMock.mock.calls[call][1].body).idempotencyKey;
  const approved = { ok: true, status: 200, json: async () => ({ approved: true, reason: 'ok' }) };

  fetchMock.mockRejectedValueOnce(new Error('offline'));
  authorize();
  expect(await screen.findByRole('alert')).toHaveTextContent('retries the same request safely');

  fetchMock.mockResolvedValueOnce(approved);
  authorize();
  expect(await screen.findByText('Approved: ok')).toBeInTheDocument();
  expect(sentKey(1)).toBe('11111111-1111-4111-8111-000000000001');
  expect(sentKey(2)).toBe(sentKey(1));

  fetchMock.mockResolvedValueOnce(approved);
  authorize();
  await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(4));
  expect(sentKey(3)).toBe('11111111-1111-4111-8111-000000000002');
});

it('freezes and unfreezes the selected card', async () => {
  const card = { token: 'card-1', accountId: '4', lastFour: '1111', status: 'CARD_STATUS_ACTIVE' };
  fetchMock.mockResolvedValueOnce({ ok: true, json: async () => ({ cards: [card] }) });
  render(<CardsPage />);
  fireEvent.click(await screen.findByRole('button', { name: /Card ending 1111/ }));

  fetchMock.mockResolvedValueOnce({ ok: true, json: async () => ({ ...card, status: 'CARD_STATUS_FROZEN' }) });
  fireEvent.click(screen.getByRole('button', { name: 'Freeze card' }));
  expect(await screen.findByText(/This card is frozen/)).toBeInTheDocument();
  expect(fetchMock).toHaveBeenLastCalledWith('/api/v1/cards', expect.objectContaining({
    method: 'PATCH',
    body: JSON.stringify({ cardToken: 'card-1', status: 'CARD_STATUS_FROZEN' }),
  }));

  fetchMock.mockResolvedValueOnce({ ok: false, json: async () => ({}) });
  fireEvent.click(screen.getByRole('button', { name: 'Unfreeze card' }));
  expect(await screen.findByRole('alert')).toHaveTextContent('could not be unfrozen');
  expect(screen.getByRole('button', { name: 'Unfreeze card' })).toBeInTheDocument();
});
