import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import PaymentsHub from '../PaymentsHub';
import { AccountsAPI } from '@/lib/api/accounts';
import { bankToday } from '@/lib/format';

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

const sam = {
  id: '597a4c24-019f-4ed6-884f-bf7cf8486f65',
  rail: 'PAYID',
  name: 'Sam Taylor',
  destination: 'sam@example.com',
  createdAt: '2026-12-01T00:00:00Z',
};
const accounts = [
  {
    id: 11,
    currency: 'AUD',
    status: 'ACTIVE',
    accountNumber: '100000111',
    accountType: 'CHECKING',
    balance: 500,
  },
  {
    id: 12,
    currency: 'USD',
    status: 'ACTIVE',
    accountNumber: '100000112',
    accountType: 'CHECKING',
    balance: 900,
  },
  {
    id: 13,
    currency: 'AUD',
    status: 'FROZEN',
    accountNumber: '100000113',
    accountType: 'SAVINGS',
    balance: 900,
  },
];
const fetchMock = jest.fn();
const originalFetch = global.fetch;
let keys = 0;
let schedules: unknown[] = [];

// The list of scheduled payments loads next to the payees, so it is answered apart from the calls under test.
const fetchApart = ((path: string, init?: RequestInit) =>
  path.endsWith('/scheduled-payments') && init?.method === 'GET'
    ? Promise.resolve(reply(200, schedules))
    : fetchMock(path, init)) as unknown as typeof fetch;

function reply(status: number, body?: unknown) {
  return { status, ok: status < 300, json: async () => body };
}

beforeEach(() => {
  keys = 0;
  const saved = new Map<string, string>();
  jest
    .mocked(sessionStorage.getItem)
    .mockImplementation(key => saved.get(key) ?? null);
  jest
    .mocked(sessionStorage.setItem)
    .mockImplementation((key, value) => void saved.set(key, value));
  jest
    .mocked(sessionStorage.removeItem)
    .mockImplementation(key => void saved.delete(key));
  Object.defineProperty(globalThis.crypto, 'randomUUID', {
    configurable: true,
    value: () => `key-${++keys}`,
  });
  jest
    .mocked(AccountsAPI.getAccounts)
    .mockResolvedValue({ success: true, data: accounts } as Awaited<
      ReturnType<typeof AccountsAPI.getAccounts>
    >);
  fetchMock.mockReset();
  global.fetch = fetchApart;
  schedules = [];
});
afterAll(() => {
  global.fetch = originalFetch;
});

async function reviewPayment(amount: string) {
  fireEvent.click(await screen.findByRole('button', { name: /^Sam Taylor/ }));
  fireEvent.change(await screen.findByLabelText('Amount'), {
    target: { value: amount },
  });
  fireEvent.click(screen.getByRole('button', { name: 'Review payment' }));
}
const sentKey = (call: number) =>
  fetchMock.mock.calls[call][1].headers['idempotency-key'];

it('pays a saved payee and shows a receipt', async () => {
  fetchMock.mockResolvedValueOnce(reply(200, [sam]));
  render(<PaymentsHub />);
  await reviewPayment('$1,000');
  expect(
    screen.getByText('You have $500.00 available in this account'),
  ).toBeInTheDocument();
  expect(screen.getAllByRole('option')).toHaveLength(1);

  fireEvent.change(screen.getByLabelText('Amount'), {
    target: { value: '84.5' },
  });
  fireEvent.change(screen.getByLabelText('Reference (optional)'), {
    target: { value: 'Dinner' },
  });
  fireEvent.click(screen.getByRole('button', { name: 'Review payment' }));
  expect(screen.getByText('$415.50')).toBeInTheDocument();

  fetchMock.mockResolvedValueOnce(
    reply(201, {
      id: 981,
      amount: 84.5,
      status: 'COMPLETED',
      createdAt: '2026-12-22T00:00:00Z',
    }),
  );
  fireEvent.click(screen.getByRole('button', { name: 'Pay $84.50' }));
  expect(await screen.findByText('Payment sent')).toBeInTheDocument();
  expect(screen.getByText('981')).toBeInTheDocument();
  expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/transactions/payments');
  expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({
    fromAccountId: 11,
    payeeId: sam.id,
    amount: '84.50',
    reference: 'Dinner',
  });
});

it('keeps the idempotency key when there was no answer and drops it after a refusal', async () => {
  fetchMock.mockResolvedValueOnce(reply(200, [sam]));
  render(<PaymentsHub />);
  await reviewPayment('20');
  const pay = () =>
    fireEvent.click(screen.getByRole('button', { name: 'Pay $20.00' }));

  fetchMock.mockRejectedValueOnce(new Error('offline'));
  pay();
  expect(await screen.findByRole('alert')).toHaveTextContent(
    'not sure this payment went through',
  );

  fetchMock.mockResolvedValueOnce(
    reply(422, {
      code: 'FRAUD_REJECTED',
      detail: 'The payment was declined by our security checks',
    }),
  );
  pay();
  await waitFor(() =>
    expect(screen.getByRole('alert')).toHaveTextContent(
      'declined by our security checks',
    ),
  );
  expect(sentKey(2)).toBe(sentKey(1));

  fetchMock.mockResolvedValueOnce(
    reply(201, {
      id: 982,
      amount: 20,
      status: 'HELD',
      createdAt: '2026-12-22T00:00:00Z',
    }),
  );
  pay();
  expect(await screen.findByText('Payment under review')).toBeInTheDocument();
  expect(sentKey(3)).not.toBe(sentKey(1));
});

it('adds a BPAY biller, naming it from its code and placing a refusal on its field', async () => {
  fetchMock.mockResolvedValueOnce(reply(200, []));
  render(<PaymentsHub />);
  await screen.findByText(/No payees yet/);
  fireEvent.click(screen.getByRole('button', { name: 'Pay someone new' }));
  fireEvent.click(screen.getByRole('radio', { name: 'BPAY' }));

  fetchMock.mockResolvedValueOnce(
    reply(200, { code: '104521', name: 'Southern Light Energy' }),
  );
  const code = screen.getByLabelText('Biller code');
  fireEvent.change(code, { target: { value: '104521' } });
  fireEvent.blur(code);
  expect(await screen.findByText('Southern Light Energy')).toBeInTheDocument();

  fetchMock.mockResolvedValueOnce(
    reply(422, {
      code: 'PAYEE_INVALID',
      field: 'crn',
      detail: 'Check the customer reference number on your bill',
    }),
  );
  const crn = screen.getByLabelText('Reference number (CRN)');
  fireEvent.change(crn, { target: { value: '1234567' } });
  fireEvent.click(screen.getByRole('button', { name: 'Save and continue' }));
  expect(
    await screen.findByText('Check the customer reference number on your bill'),
  ).toBeInTheDocument();
  expect(crn).toHaveAttribute('aria-invalid', 'true');

  fetchMock.mockResolvedValueOnce(
    reply(201, {
      ...sam,
      id: 'b',
      rail: 'BPAY',
      name: 'Southern Light Energy',
      destination: '104521 1234566',
    }),
  );
  fireEvent.change(crn, { target: { value: '1234566' } });
  fireEvent.click(screen.getByRole('button', { name: 'Save and continue' }));
  expect(
    await screen.findByRole('heading', { name: 'Pay Southern Light Energy' }),
  ).toBeInTheDocument();
  expect(
    screen.queryByLabelText('Reference (optional)'),
  ).not.toBeInTheDocument();
});

it('asks before removing a payee', async () => {
  fetchMock.mockResolvedValueOnce(reply(200, [sam]));
  render(<PaymentsHub />);
  fireEvent.click(
    await screen.findByRole('button', { name: 'Remove Sam Taylor' }),
  );
  expect(fetchMock).toHaveBeenCalledTimes(1);
  fetchMock.mockResolvedValueOnce(reply(204));
  fireEvent.click(screen.getByRole('button', { name: 'Remove' }));
  expect(await screen.findByText(/No payees yet/)).toBeInTheDocument();
  expect(fetchMock.mock.calls[1][1].method).toBe('DELETE');
});

it('schedules a repeating payment, lists it and cancels it', async () => {
  fetchMock.mockResolvedValueOnce(reply(200, [sam]));
  render(<PaymentsHub />);
  fireEvent.click(await screen.findByRole('button', { name: /^Sam Taylor/ }));
  fireEvent.click(await screen.findByLabelText('Later, or repeat it'));
  // More than today's balance is fine: the money is needed on the day.
  fireEvent.change(screen.getByLabelText('Amount'), {
    target: { value: '620' },
  });
  fireEvent.change(screen.getByLabelText('How often'), {
    target: { value: 'FORTNIGHTLY' },
  });
  fireEvent.click(screen.getByRole('button', { name: 'Review payment' }));
  expect(
    screen.getByText('Choose a date from today to a year from now'),
  ).toBeInTheDocument();
  const start = bankToday(new Date(Date.now() + 7 * 86_400_000));
  fireEvent.change(screen.getByLabelText('First payment'), {
    target: { value: start },
  });
  fireEvent.click(screen.getByRole('button', { name: 'Review payment' }));

  const schedule = {
    id: 'a97a4c24-019f-4ed6-884f-bf7cf8486f65',
    payeeName: 'Sam Taylor',
    amount: '620.00',
    frequency: 'FORTNIGHTLY',
    startDate: start,
    nextDate: start,
    status: 'ACTIVE',
    lastRun: {
      date: '2026-12-01',
      outcome: 'FAILED',
      failureDetail: 'Insufficient funds',
    },
  };
  fetchMock.mockResolvedValueOnce(reply(201, schedule));
  schedules = [schedule];
  fireEvent.click(screen.getByRole('button', { name: 'Schedule $620.00' }));
  expect(await screen.findByText('Payment scheduled')).toBeInTheDocument();
  expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({
    fromAccountId: 11,
    payeeId: sam.id,
    amount: '620.00',
    frequency: 'FORTNIGHTLY',
    startDate: start,
  });
  expect(sentKey(1)).toBe('key-1');
  expect(
    await screen.findByText('Not paid on 1 Dec 2026: Insufficient funds'),
  ).toBeInTheDocument();

  schedules = [];
  fetchMock.mockResolvedValueOnce(reply(204));
  fireEvent.click(
    screen.getByRole('button', { name: 'Cancel payment to Sam Taylor' }),
  );
  fireEvent.click(screen.getByRole('button', { name: 'Yes, cancel' }));
  expect(await screen.findByText(/^Nothing coming up/)).toBeInTheDocument();
  expect(fetchMock.mock.calls[2][0]).toBe(
    `/api/v1/transactions/scheduled-payments/${schedule.id}`,
  );
});

it('warns when the name does not fit the account and saves the name on it', async () => {
  fetchMock.mockResolvedValueOnce(reply(200, []));
  render(<PaymentsHub />);
  fireEvent.click(await screen.findByRole('button', { name: 'Add payee' }));
  for (const [label, value] of [
    ['Account name', 'S Taylor'],
    ['BSB', '999-001'],
    ['Account number', '123456789'],
  ])
    fireEvent.change(screen.getByLabelText(label), { target: { value } });

  fetchMock.mockResolvedValueOnce(reply(200, { result: 'NO_MATCH' }));
  fireEvent.click(screen.getByRole('button', { name: 'Save and continue' }));
  expect(
    await screen.findByText('The name doesn’t match this account'),
  ).toBeInTheDocument();
  fireEvent.change(screen.getByLabelText('Account name'), {
    target: { value: 'Sam Tayler' },
  });
  expect(screen.queryByRole('alert')).not.toBeInTheDocument();

  fetchMock
    .mockResolvedValueOnce(
      reply(200, { result: 'CLOSE_MATCH', accountName: 'Sam Taylor' }),
    )
    .mockResolvedValueOnce(reply(201, sam));
  fireEvent.click(screen.getByRole('button', { name: 'Save and continue' }));
  fireEvent.click(
    await screen.findByRole('button', { name: 'Use Sam Taylor' }),
  );
  await screen.findByLabelText('Amount');
  expect(JSON.parse(fetchMock.mock.calls[3][1].body).name).toBe('Sam Taylor');
});
