import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import CreditCardApplicationPage from '../page';
import { CreditCardsAPI } from '@/lib/api/credit-cards';

const push = jest.fn();
jest.mock('next/navigation', () => ({ useRouter: () => ({ push }) }));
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

const apply = jest.spyOn(CreditCardsAPI, 'apply');

function fill(limit: string, income: string, expenses: string) {
  render(<CreditCardApplicationPage />);
  for (const [label, value] of [
    ['Credit limit you would like', limit],
    ['Monthly income after tax', income],
    ['Monthly expenses', expenses],
  ])
    fireEvent.change(screen.getByLabelText(label), { target: { value } });
  fireEvent.click(screen.getByRole('button', { name: 'Apply' }));
}

beforeEach(() => jest.clearAllMocks());

it('opens the card when the application is approved', async () => {
  apply.mockResolvedValue({
    approved: true,
    maximumLimit: 9000,
    account: { id: 77 } as never,
  });
  fill('3000', '6000', '3500.50');
  await waitFor(() => expect(push).toHaveBeenCalledWith('/accounts/77'));
  expect(apply).toHaveBeenCalledWith({
    requestedLimit: 3000,
    monthlyIncome: 6000,
    monthlyExpenses: 3500.5,
  });
});

it('says how much it could offer instead', async () => {
  apply.mockResolvedValue({ approved: false, maximumLimit: 2600 });
  fill('5000', '3100', '3000');
  expect(await screen.findByText(/most we can offer is \$2,600/)).toBeVisible();
  expect(push).not.toHaveBeenCalled();
});

it('does not suggest a limit below the smallest one offered', async () => {
  apply.mockResolvedValue({ approved: false, maximumLimit: 0 });
  fill('1000', '3000', '3000');
  expect(await screen.findByText(/hard to repay/)).toBeVisible();
});

it('checks the form before sending it', () => {
  fill('1050', '', 'lots');
  expect(screen.getByText(/whole hundred/)).toBeVisible();
  expect(screen.getByText('Enter your monthly income.')).toBeVisible();
  expect(screen.getByText('Enter your monthly expenses.')).toBeVisible();
  expect(apply).not.toHaveBeenCalled();
});
