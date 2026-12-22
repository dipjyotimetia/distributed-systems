import { fireEvent, render, screen } from '@testing-library/react';
import type { ReactNode } from 'react';
import SpendingPage from '../page';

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

const fetchMock = jest.fn();
const originalFetch = global.fetch;
beforeEach(() => {
  jest.useFakeTimers({ now: new Date('2026-12-22T02:00:00Z') });
  fetchMock.mockReset();
  global.fetch = fetchMock;
});
afterEach(() => jest.useRealTimers());
afterAll(() => {
  global.fetch = originalFetch;
});

const reply = (body: unknown) => ({
  ok: true,
  status: 200,
  json: async () => body,
});
const bucket = (
  category: string,
  total: string,
  count = 1,
  currency = 'AUD',
) => ({ category, currency, count, total });

it('totals each currency apart, largest category first, and steps back a month', async () => {
  fetchMock.mockResolvedValueOnce(
    reply({
      spending: [
        bucket('DINING', '10.10'),
        bucket('UTILITIES', '184.35', 2),
        bucket('TRAVEL', '50.00', 1, 'USD'),
      ],
      income: [bucket('INCOME', '2150.00')],
      internalTransfers: [],
    }),
  );
  render(<SpendingPage />);
  expect(await screen.findByText('$194.45')).toBeInTheDocument();
  expect(screen.getByText('$2,150.00')).toBeInTheDocument();
  expect(
    screen.getByRole('region', { name: 'USD spending' }),
  ).toBeInTheDocument();
  expect(screen.getAllByRole('listitem')[0]).toHaveTextContent(
    'Bills and utilities2 payments',
  );
  expect(fetchMock.mock.calls[0][0]).toBe(
    '/api/v1/transactions/spending?start=2026-12-01&end=2027-01-01',
  );

  fetchMock.mockResolvedValueOnce(
    reply({ spending: [], income: [], internalTransfers: [] }),
  );
  fireEvent.click(screen.getByRole('button', { name: 'Previous month' }));
  expect(
    await screen.findByText('Nothing in November 2026'),
  ).toBeInTheDocument();
  expect(fetchMock.mock.calls[1][0]).toBe(
    '/api/v1/transactions/spending?start=2026-11-01&end=2026-12-01',
  );
});
