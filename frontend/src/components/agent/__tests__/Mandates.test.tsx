import {
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import Mandates from '../Mandates';
import { AccountsAPI } from '@/lib/api/accounts';
import {
  validateMandate,
  type MandateFormValues,
} from '@/lib/mandate-validation';

jest.mock('@/lib/api/accounts', () => ({
  AccountsAPI: { getAccounts: jest.fn() },
}));

const fetchMock = jest.fn();
const originalFetch = global.fetch;
const reply = (status: number, payload?: unknown) => ({
  status,
  ok: status < 300,
  json: async () => payload,
});

const mandate = {
  id: '5c11a3a3-f4ac-4d53-b582-abee1faee09b',
  fromAccountId: 11,
  payeeAccountIds: [22, 23],
  currency: 'AUD',
  maxAmountPerPayment: '100.0000',
  maxTotalAmount: '500.0000',
  maxUses: 5,
  stepUpThreshold: '50.0000',
  validUntil: '2027-01-01T00:00:00Z',
  purpose: 'Rent',
  status: 'ACTIVE',
  usedAmount: '100.0000',
  usedCount: 1,
  remainingAmount: '400.0000',
  createdAt: '2026-12-01T00:00:00Z',
  revokedAt: null,
};

beforeEach(() => {
  fetchMock.mockReset();
  global.fetch = fetchMock;
  jest.mocked(AccountsAPI.getAccounts).mockResolvedValue({
    success: true,
    data: [
      {
        id: 11,
        currency: 'AUD',
        status: 'ACTIVE',
        accountNumber: '00000111',
        accountType: 'CHECKING',
      },
    ],
  } as Awaited<ReturnType<typeof AccountsAPI.getAccounts>>);
});
afterAll(() => {
  global.fetch = originalFetch;
});

const base: MandateFormValues = {
  fromAccountId: '11',
  payeeAccountIds: '22, 23',
  currency: 'aud',
  maxAmountPerPayment: '100',
  maxTotalAmount: '500',
  maxUses: '5',
  stepUpThreshold: '',
  validUntil: '2027-01-01T00:00',
  purpose: 'Rent',
};
const now = new Date('2026-12-03T00:00:00Z');

describe('validateMandate', () => {
  it('builds the API body for valid input', () => {
    const { errors, body } = validateMandate(base, now);
    expect(errors).toEqual({});
    expect(body).toMatchObject({
      fromAccountId: 11,
      payeeAccountIds: [22, 23],
      currency: 'AUD',
      maxAmountPerPayment: '100',
      maxTotalAmount: '500',
      maxUses: 5,
      purpose: 'Rent',
    });
    expect(body).not.toHaveProperty('stepUpThreshold');
  });

  it.each<[string, Partial<MandateFormValues>, keyof MandateFormValues]>([
    ['no payees', { payeeAccountIds: '' }, 'payeeAccountIds'],
    ['duplicate payees', { payeeAccountIds: '22 22' }, 'payeeAccountIds'],
    ['source as payee', { payeeAccountIds: '11' }, 'payeeAccountIds'],
    [
      '21 payees',
      {
        payeeAccountIds: Array.from({ length: 21 }, (_, i) => i + 20).join(','),
      },
      'payeeAccountIds',
    ],
    ['bad currency', { currency: 'AU' }, 'currency'],
    ['zero per-payment', { maxAmountPerPayment: '0' }, 'maxAmountPerPayment'],
    [
      'five decimals',
      { maxAmountPerPayment: '1.00001' },
      'maxAmountPerPayment',
    ],
    ['total below per-payment', { maxTotalAmount: '99' }, 'maxTotalAmount'],
    ['uses zero', { maxUses: '0' }, 'maxUses'],
    ['uses 1001', { maxUses: '1001' }, 'maxUses'],
    ['negative step-up', { stepUpThreshold: '-1' }, 'stepUpThreshold'],
    ['past date', { validUntil: '2026-01-01T00:00' }, 'validUntil'],
    ['over 366 days', { validUntil: '2028-01-01T00:00' }, 'validUntil'],
    ['blank purpose', { purpose: '  ' }, 'purpose'],
    ['long purpose', { purpose: 'x'.repeat(201) }, 'purpose'],
  ])('rejects %s', (_name, change, field) => {
    const { errors, body } = validateMandate({ ...base, ...change }, now);
    expect(errors[field]).toBeTruthy();
    expect(body).toBeUndefined();
  });

  it('accepts a zero step-up threshold', () => {
    expect(
      validateMandate({ ...base, stepUpThreshold: '0' }, now).body
        ?.stepUpThreshold,
    ).toBe('0');
  });
});

it('shows validation errors and sends nothing when the form is invalid', async () => {
  fetchMock.mockResolvedValue(reply(200, []));
  render(<Mandates />);
  await screen.findByText(
    'You have not given your AI assistant any mandates yet.',
  );
  fireEvent.click(screen.getByRole('button', { name: 'Create mandate' }));
  expect(
    await screen.findByText('Choose the account the agent pays from.'),
  ).toBeInTheDocument();
  expect(
    screen.getByText('Enter at least one payee account ID.'),
  ).toBeInTheDocument();
  expect(
    fetchMock.mock.calls.filter(([, init]) => init?.method === 'POST'),
  ).toHaveLength(0);
});

it('lists mandates with usage, revokes after confirmation and shows payment history', async () => {
  fetchMock
    .mockResolvedValueOnce(reply(200, [mandate]))
    .mockResolvedValueOnce(
      reply(200, [
        {
          transactionId: 91,
          toAccountId: 22,
          amount: '100.0000',
          agentRunId: 'r',
          createdAt: '2026-12-02T00:00:00Z',
        },
      ]),
    )
    .mockResolvedValueOnce(reply(200, { ...mandate, status: 'REVOKED' }))
    .mockResolvedValueOnce(reply(200, [{ ...mandate, status: 'REVOKED' }]));
  render(<Mandates />);
  expect(await screen.findByText('Rent')).toBeInTheDocument();
  expect(screen.getByText(/400\.0000 AUD/)).toBeInTheDocument();
  expect(screen.getByText(/1 of 5/)).toBeInTheDocument();

  fireEvent.click(screen.getByRole('button', { name: 'Payment history' }));
  expect(await screen.findByText(/transaction #91/)).toBeInTheDocument();

  fireEvent.click(screen.getByRole('button', { name: 'Revoke' }));
  const dialog = screen.getByRole('alertdialog');
  expect(fetchMock).toHaveBeenCalledTimes(2);
  fireEvent.click(
    within(dialog).getByRole('button', { name: 'Confirm revoke' }),
  );
  await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(4));
  expect(fetchMock.mock.calls[2][0]).toBe(
    `/api/v1/transactions/mandates/${mandate.id}/revoke`,
  );
  expect(fetchMock.mock.calls[2][1]).toEqual(
    expect.objectContaining({ method: 'POST' }),
  );
  expect(await screen.findByText('Revoked')).toBeInTheDocument();
});

it('creates a mandate through the proxy route with the validated body', async () => {
  fetchMock
    .mockResolvedValueOnce(reply(200, []))
    .mockResolvedValueOnce(reply(201, mandate))
    .mockResolvedValueOnce(reply(200, [mandate]));
  render(<Mandates />);
  await screen.findByText(
    'You have not given your AI assistant any mandates yet.',
  );
  await screen.findByRole('option', { name: /ending 0111/ });
  const type = (label: string, value: string) =>
    fireEvent.change(screen.getByLabelText(label), { target: { value } });
  type('Pay from account', '11');
  type('Payee account IDs', '22, 23');
  type('Per-payment cap', '100');
  type('Total cap', '500');
  type(
    'Valid until',
    new Date(Date.now() + 30 * 86400000).toISOString().slice(0, 16),
  );
  type('Purpose', 'Rent');
  expect(screen.getByLabelText('Currency')).toHaveValue('AUD');
  fireEvent.click(screen.getByRole('button', { name: 'Create mandate' }));
  await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(3));
  expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/transactions/mandates');
  expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toMatchObject({
    fromAccountId: 11,
    payeeAccountIds: [22, 23],
    currency: 'AUD',
    maxUses: 10,
    purpose: 'Rent',
  });
});
