import { act, fireEvent, render, screen } from '@testing-library/react';
import type { ReactNode } from 'react';
import TransferPage from '../page';
import { AccountsAPI } from '@/lib/api/accounts';
import { requestFxQuote, submitQuotedTransfer } from '@/lib/api/fx-transfer';

jest.mock('next/navigation', () => ({
  useParams: () => ({ id: '61' }),
  useSearchParams: () => ({ get: () => null }),
  useRouter: () => ({ push: jest.fn() }),
  usePathname: () => '/accounts/61/transfer',
}));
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
  AccountsAPI: { getAccount: jest.fn(), getAccounts: jest.fn() },
}));
const submit = jest.fn();
jest.mock('@/lib/api/movements', () => ({
  useMovement: () => ({
    submit,
    startNew: jest.fn(),
    submission: undefined,
    failure: '',
    ready: true,
  }),
}));
jest.mock('@/lib/api/fx-transfer', () => ({
  currencyDecimals: jest.requireActual('@/lib/api/fx-transfer')
    .currencyDecimals,
  isValidAmount: jest.requireActual('@/lib/api/fx-transfer').isValidAmount,
  quoteTtlMs: () => 30_000,
  describeFxFailure: jest.fn(),
  requestFxQuote: jest.fn(),
  submitQuotedTransfer: jest.fn(),
}));

const account = (id: number, currency: string, accountNumber: string) => ({
  id,
  userId: 1,
  accountNumber,
  accountType: 'CHECKING' as const,
  balance: 5000,
  currency,
  status: 'ACTIVE' as const,
  createdAt: '',
  updatedAt: '',
});

const accounts = [
  account(61, 'AUD', 'AUD-61'),
  account(62, 'JPY', 'JPY-62'),
  account(63, 'AUD', 'AUD-63'),
];

async function renderPage() {
  jest
    .mocked(AccountsAPI.getAccount)
    .mockResolvedValue({ success: true, data: accounts[0] });
  jest
    .mocked(AccountsAPI.getAccounts)
    .mockResolvedValue({ success: true, data: accounts });
  await act(async () => {
    render(<TransferPage />);
  });
}

async function fill(destination: string, amount: string) {
  await act(async () => {
    fireEvent.change(screen.getByLabelText('To account'), {
      target: { value: destination },
    });
    fireEvent.change(screen.getByLabelText(/^Amount/), {
      target: { value: amount },
    });
    fireEvent.change(screen.getByLabelText(/^Description/), {
      target: { value: 'rent' },
    });
  });
}

beforeEach(() => {
  jest.clearAllMocks();
  Object.defineProperty(globalThis, 'crypto', {
    value: { randomUUID: () => 'key-1' },
    configurable: true,
  });
});

it('keeps the same-currency form on the typed movement', async () => {
  await renderPage();
  await fill('63', '25.00');

  expect(screen.queryByTestId('fx-transfer-panel')).toBeNull();
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Review transfer' }));
  });
  // Nothing moves until the customer confirms the summary.
  expect(submit).not.toHaveBeenCalled();
  expect(
    screen.getByRole('heading', { name: 'Check your transfer' }),
  ).toBeInTheDocument();
  expect(screen.getByText('Everyday account •••• D-63')).toBeInTheDocument();
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Confirm transfer' }));
  });
  expect(submit).toHaveBeenCalledWith(
    expect.objectContaining({
      type: 'TRANSFER',
      toAccountId: 63,
      money: { currency: 'AUD', amount: '25.00' },
    }),
  );
  expect(requestFxQuote).not.toHaveBeenCalled();
});

it('asks for a quote instead of submitting when the accounts hold different currencies', async () => {
  jest.mocked(requestFxQuote).mockResolvedValue({
    quoteId: 'q1',
    sourceCurrency: 'AUD',
    targetCurrency: 'JPY',
    rate: '98.01000000',
    midRate: '98.50000000',
    spreadBps: '50',
    createdAt: '2026-12-01T10:00:00Z',
    expiresAt: '2026-12-01T10:00:30Z',
    targetAmount: '9800',
  });
  jest
    .mocked(submitQuotedTransfer)
    .mockResolvedValue({ id: 3, status: 'COMPLETED', amount: 100 });
  await renderPage();
  await fill('62', '100.00');

  expect(screen.getByTestId('fx-transfer-panel')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: 'Review transfer' })).toBeNull();

  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Get quote' }));
  });
  expect(requestFxQuote).toHaveBeenCalledWith({
    sourceCurrency: 'AUD',
    targetCurrency: 'JPY',
    sourceAmount: '100.00',
  });
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Confirm and send' }));
  });
  expect(submitQuotedTransfer).toHaveBeenCalledWith(
    expect.objectContaining({
      fromAccountId: 61,
      toAccountId: 62,
      quoteId: 'q1',
      amount: '100.00',
    }),
  );
  expect(submit).not.toHaveBeenCalled();
  // The inputs lock once the transfer is accepted.
  expect(screen.getByLabelText('To account')).toBeDisabled();
});

it('drops a quote when the amount changes', async () => {
  jest.mocked(requestFxQuote).mockResolvedValue({
    quoteId: 'q1',
    sourceCurrency: 'AUD',
    targetCurrency: 'JPY',
    rate: '98.01000000',
    midRate: '98.50000000',
    spreadBps: '50',
    createdAt: '2026-12-01T10:00:00Z',
    expiresAt: '2026-12-01T10:00:30Z',
    targetAmount: '9800',
  });
  await renderPage();
  await fill('62', '100.00');
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Get quote' }));
  });
  expect(
    screen.getByRole('button', { name: 'Confirm and send' }),
  ).toBeInTheDocument();

  await act(async () => {
    fireEvent.change(screen.getByLabelText(/^Amount/), {
      target: { value: '120.00' },
    });
  });
  expect(screen.queryByRole('button', { name: 'Confirm and send' })).toBeNull();
  expect(screen.getByRole('button', { name: 'Get quote' })).toBeEnabled();
});

it('refuses a transfer larger than the available balance', async () => {
  await renderPage();
  await fill('63', '6000.00');
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Review transfer' }));
  });
  expect(screen.getByRole('alert')).toHaveTextContent(
    'more than the $5,000.00 available',
  );
  expect(screen.queryByRole('button', { name: 'Confirm transfer' })).toBeNull();
  expect(submit).not.toHaveBeenCalled();
});
