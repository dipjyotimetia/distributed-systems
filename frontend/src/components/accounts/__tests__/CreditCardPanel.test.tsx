import { render, screen } from '@testing-library/react';
import CreditCardPanel from '../CreditCardPanel';
import { AccountsAPI, type Account } from '@/lib/api/accounts';
import { CreditCardsAPI, type CreditCard } from '@/lib/api/credit-cards';

const account = (id: number, extra: Partial<Account>): Account => ({
  id,
  userId: 1,
  accountNumber: '123456789',
  accountType: 'CHECKING',
  balance: 500,
  currency: 'AUD',
  status: 'ACTIVE',
  createdAt: '',
  updatedAt: '',
  ...extra,
});

const card: CreditCard = {
  accountId: 9,
  annualRate: 0.1999,
  creditLimit: 3000,
  owing: 1250,
  available: 1750,
  lateFee: 20,
  chargingInterest: false,
  interestToDate: 0,
  statement: {
    statementDate: '2026-11-30',
    dueDate: '2026-12-25',
    closingBalance: 1000,
    minimumDue: 25,
    paid: 0,
    remaining: 1000,
    minimumRemaining: 25,
    outcome: null,
  },
  activity: [
    {
      id: 2,
      postedAt: '2026-12-03T01:00:00Z',
      amount: -42.5,
      source: 'MOVEMENT',
      description: 'Corner Cafe',
    },
    {
      id: 1,
      postedAt: '2026-12-02T01:00:00Z',
      amount: 100,
      source: 'MOVEMENT',
      description: null,
    },
  ],
};

async function show(change: Partial<CreditCard> = {}) {
  jest.spyOn(CreditCardsAPI, 'get').mockResolvedValue({ ...card, ...change });
  jest.spyOn(AccountsAPI, 'getAccounts').mockResolvedValue({
    success: true,
    data: [
      account(9, { accountType: 'CREDIT', creditLimit: 3000 }),
      account(5, { accountType: 'SAVINGS' }),
      account(4, {}),
    ],
  });
  render(<CreditCardPanel accountId={9} />);
  await screen.findByText('Repayments');
}

it('links each repayment to a transfer from the everyday account', async () => {
  await show();
  const href = async (name: RegExp) =>
    (await screen.findByRole('link', { name })).getAttribute('href');
  expect(await href(/minimum/)).toBe('/accounts/4/transfer?to=9&amount=25.00');
  expect(await href(/statement balance/)).toBe(
    '/accounts/4/transfer?to=9&amount=1000.00',
  );
  expect(await href(/everything/)).toBe(
    '/accounts/4/transfer?to=9&amount=1250.00',
  );
  expect(await href(/another amount/)).toBe('/accounts/4/transfer?to=9');
});

it('names the merchant and tells spending from repayments', async () => {
  await show();
  expect(screen.getByText('Corner Cafe')).toBeVisible();
  expect(screen.getByText('−$42.50')).toBeVisible();
  expect(screen.getByText('Repayment')).toBeVisible();
  expect(screen.getByText('+$100.00')).toBeVisible();
});

it('explains interest once a statement was not paid in full', async () => {
  await show({
    chargingInterest: true,
    interestToDate: 4.1,
    statement: { ...card.statement!, outcome: 'MISSED' },
  });
  expect(
    screen.getByText(/charged 19.99% a year.*\$4.10 so far/),
  ).toBeVisible();
  expect(screen.getByText(/late fee was added/)).toBeVisible();
});

it('works before the first statement', async () => {
  await show({ statement: null, owing: 0, activity: [] });
  expect(screen.getByText(/first statement arrives/)).toBeVisible();
  expect(screen.queryByRole('link', { name: /Pay/ })).toBeNull();
});
