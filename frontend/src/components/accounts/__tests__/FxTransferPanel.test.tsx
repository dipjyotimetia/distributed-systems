import { act, fireEvent, render, screen } from '@testing-library/react';
import FxTransferPanel from '../FxTransferPanel';
import type { Account } from '@/lib/api/accounts';
import { requestFxQuote, submitQuotedTransfer } from '@/lib/api/fx-transfer';

const quoteMock = jest.mocked(requestFxQuote);
const transferMock = jest.mocked(submitQuotedTransfer);

const account = (id: number, currency: string): Account => ({
  id,
  userId: 1,
  accountNumber: `ACC${id}`,
  accountType: 'CHECKING',
  balance: 1000,
  currency,
  status: 'ACTIVE',
  createdAt: '',
  updatedAt: '',
});

const aud = account(61, 'AUD');
const jpy = account(62, 'JPY');

function quote(id: string, ttlSeconds = 30) {
  const created = new Date('2026-12-01T10:00:00Z');
  return {
    quoteId: id,
    sourceCurrency: 'AUD',
    targetCurrency: 'JPY',
    rate: '98.01000000',
    midRate: '98.50000000',
    spreadBps: '50',
    createdAt: created.toISOString(),
    expiresAt: new Date(created.getTime() + ttlSeconds * 1000).toISOString(),
    targetAmount: '9801',
  };
}

class Rejection extends Error {
  constructor(
    public code: string,
    public status: number,
  ) {
    super(code);
  }
}

// The failure descriptions themselves are covered in the client test; here a rejection carries its code.
jest.mock('@/lib/api/fx-transfer', () => {
  const failures: Record<string, unknown> = {
    FX_QUOTE_EXPIRED: {
      kind: 'expired',
      requote: true,
      message: 'This quote has expired. Get a new quote to continue.',
    },
    FX_QUOTE_ALREADY_USED: {
      kind: 'used',
      requote: true,
      message: 'This quote was already used.',
    },
    UNAVAILABLE: {
      kind: 'unavailable',
      requote: false,
      message: 'The service is temporarily unavailable.',
    },
  };
  return {
    quoteTtlMs: jest.requireActual('@/lib/api/fx-transfer').quoteTtlMs,
    requestFxQuote: jest.fn(),
    submitQuotedTransfer: jest.fn(),
    describeFxFailure: jest.fn(
      async (error: { code: string }) => failures[error.code],
    ),
  };
});

function renderPanel(
  props: Partial<React.ComponentProps<typeof FxTransferPanel>> = {},
) {
  return render(
    <FxTransferPanel
      from={aud}
      to={jpy}
      amount='100.00'
      description='rent'
      {...props}
    />,
  );
}

async function click(name: string) {
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name }));
  });
}

beforeEach(() => {
  jest.useFakeTimers();
  jest.setSystemTime(new Date('2026-12-01T10:00:00Z'));
  quoteMock.mockReset();
  transferMock.mockReset();
  let n = 0;
  Object.defineProperty(globalThis, 'crypto', {
    value: { randomUUID: () => `key-${++n}` },
    configurable: true,
  });
});

afterEach(() => jest.useRealTimers());

it('shows the rate, the amount that arrives and the expiry, then sends the transfer with the quote id', async () => {
  quoteMock.mockResolvedValue(quote('q1'));
  transferMock.mockResolvedValue({
    id: 42,
    status: 'COMPLETED',
    amount: 100,
    fxQuoteId: 'q1',
    fxRate: '98.01000000',
    fxSourceCurrency: 'AUD',
    fxTargetCurrency: 'JPY',
    fxConvertedAmount: '9801',
  });
  renderPanel();

  await click('Get quote');
  expect(quoteMock).toHaveBeenCalledWith({
    sourceCurrency: 'AUD',
    targetCurrency: 'JPY',
    sourceAmount: '100.00',
  });
  expect(screen.getByText('1 AUD = 98.01000000 JPY')).toBeInTheDocument();
  expect(screen.getByText('¥9,801')).toBeInTheDocument();
  expect(screen.getByText('30s')).toBeInTheDocument();

  await click('Confirm and send');
  expect(transferMock).toHaveBeenCalledWith({
    fromAccountId: 61,
    toAccountId: 62,
    amount: 100,
    description: 'rent',
    quoteId: 'q1',
    idempotencyKey: 'key-1',
  });
  expect(screen.getByText('Transfer completed.')).toBeInTheDocument();
  expect(
    screen.getByText(/¥9,801 received at 98.01000000/),
  ).toBeInTheDocument();
});

it('counts down and replaces an expired quote with a request for a new one', async () => {
  quoteMock
    .mockResolvedValueOnce(quote('q1', 5))
    .mockResolvedValueOnce(quote('q2'));
  renderPanel();
  await click('Get quote');
  expect(screen.getByText('5s')).toBeInTheDocument();

  await act(async () => {
    jest.advanceTimersByTime(3000);
  });
  expect(screen.getByText('2s')).toBeInTheDocument();

  await act(async () => {
    jest.advanceTimersByTime(3000);
  });
  expect(screen.getByRole('alert')).toHaveTextContent('This quote has expired');
  expect(screen.queryByRole('button', { name: 'Confirm and send' })).toBeNull();

  await click('Get a new quote');
  expect(quoteMock).toHaveBeenCalledTimes(2);
  expect(
    screen.getByRole('button', { name: 'Confirm and send' }),
  ).toBeInTheDocument();
  expect(transferMock).not.toHaveBeenCalled();
});

it('reports a quote the server calls expired and offers a new one', async () => {
  quoteMock.mockResolvedValue(quote('q1'));
  transferMock.mockRejectedValue(new Rejection('FX_QUOTE_EXPIRED', 422));
  renderPanel();
  await click('Get quote');
  await click('Confirm and send');
  expect(screen.getByRole('alert')).toHaveTextContent('This quote has expired');
  expect(screen.queryByRole('button', { name: 'Confirm and send' })).toBeNull();
  expect(screen.getByRole('button', { name: 'Get a new quote' })).toBeEnabled();
});

it('reports a quote that was already used and does not offer to resend it', async () => {
  quoteMock.mockResolvedValue(quote('q1'));
  transferMock.mockRejectedValue(new Rejection('FX_QUOTE_ALREADY_USED', 409));
  renderPanel();
  await click('Get quote');
  await click('Confirm and send');
  expect(screen.getByRole('alert')).toHaveTextContent('already used');
  expect(screen.queryByRole('button', { name: 'Confirm and send' })).toBeNull();
});

it('retries a transient failure with the same idempotency key', async () => {
  quoteMock.mockResolvedValue(quote('q1'));
  transferMock
    .mockRejectedValueOnce(new Rejection('UNAVAILABLE', 503))
    .mockResolvedValueOnce({
      id: 9,
      status: 'HELD',
      amount: 100,
      fxConvertedAmount: '9801',
      fxTargetCurrency: 'JPY',
    });
  renderPanel();
  await click('Get quote');
  await click('Confirm and send');
  expect(screen.getByRole('alert')).toHaveTextContent(
    'temporarily unavailable',
  );

  await click('Confirm and send');
  expect(transferMock).toHaveBeenCalledTimes(2);
  expect(transferMock.mock.calls[1][0].idempotencyKey).toBe(
    transferMock.mock.calls[0][0].idempotencyKey,
  );
  expect(screen.getByText(/held for review/)).toBeInTheDocument();
});

it('does not ask for a quote for an invalid amount', () => {
  renderPanel({ amount: '0' });
  expect(screen.getByRole('button', { name: 'Get quote' })).toBeDisabled();
});

it('tells the caller once the transfer was accepted', async () => {
  quoteMock.mockResolvedValue(quote('q1'));
  transferMock.mockResolvedValue({ id: 1, status: 'COMPLETED', amount: 100 });
  const onSettled = jest.fn();
  renderPanel({ onSettled });
  await click('Get quote');
  await click('Confirm and send');
  expect(onSettled).toHaveBeenCalledTimes(1);
});
