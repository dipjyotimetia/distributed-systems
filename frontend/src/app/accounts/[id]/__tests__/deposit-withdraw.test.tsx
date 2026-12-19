import { act, fireEvent, render, screen } from '@testing-library/react';
import type { ReactNode } from 'react';
import DepositPage from '../deposit/page';
import WithdrawPage from '../withdraw/page';
import { AccountsAPI } from '@/lib/api/accounts';

jest.mock('next/navigation', () => ({
  useParams: () => ({ id: '61' }),
  useRouter: () => ({ push: jest.fn() }),
  usePathname: () => '/accounts/61',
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
  AccountsAPI: { getAccount: jest.fn() },
}));

const submit = jest.fn();
let movementState: Record<string, unknown> = {};
jest.mock('@/lib/api/movements', () => ({
  useMovement: () => ({
    submit,
    startNew: jest.fn(),
    submission: undefined,
    failure: '',
    ready: true,
    signedOut: false,
    ...movementState,
  }),
}));

const account = (status: 'ACTIVE' | 'FROZEN' = 'ACTIVE') => ({
  id: 61,
  userId: 1,
  accountNumber: 'USD-61',
  accountType: 'CHECKING' as const,
  balance: 500,
  currency: 'USD',
  status,
  createdAt: '',
  updatedAt: '',
});

async function renderPage(
  Page: React.FC,
  status: 'ACTIVE' | 'FROZEN' = 'ACTIVE',
) {
  jest
    .mocked(AccountsAPI.getAccount)
    .mockResolvedValue({ success: true, data: account(status) });
  await act(async () => {
    render(<Page />);
  });
}

async function fill(amount: string) {
  await act(async () => {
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
  movementState = {};
});

describe.each([
  {
    name: 'deposit',
    Page: DepositPage,
    button: 'Review deposit',
    confirm: 'Confirm deposit',
    intent: { type: 'DEPOSIT', toAccountId: 61 },
  },
  {
    name: 'withdrawal',
    Page: WithdrawPage,
    button: 'Review withdrawal',
    confirm: 'Confirm withdrawal',
    intent: { type: 'WITHDRAWAL', fromAccountId: 61 },
  },
])('$name page', ({ name, Page, button, confirm, intent }) => {
  it('announces the loading state', () => {
    jest
      .mocked(AccountsAPI.getAccount)
      .mockReturnValue(new Promise(() => undefined));
    render(<Page />);
    expect(screen.getByRole('status')).toHaveTextContent(
      'Loading account details',
    );
  });

  it('shows a review step and submits the typed movement only on confirm', async () => {
    await renderPage(Page);
    await fill('25.00');
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: button }));
    });
    expect(submit).not.toHaveBeenCalled();
    expect(
      screen.getByRole('heading', { name: `Check your ${name}` }),
    ).toBeInTheDocument();
    expect(screen.getByText('USD 25.00')).toBeInTheDocument();

    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: 'Edit' }));
    });
    expect(screen.getByLabelText(/^Amount/)).toHaveValue(25);
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: button }));
    });
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: confirm }));
    });
    expect(submit).toHaveBeenCalledWith({
      ...intent,
      money: { currency: 'USD', amount: '25.00' },
      description: 'rent',
    });
  });

  it('rejects an invalid amount without submitting', async () => {
    await renderPage(Page);
    await fill('0');
    // Submit the form directly: the browser's own min= check would stop a click first.
    await act(async () => {
      fireEvent.submit(
        screen.getByRole('button', { name: button }).closest('form')!,
      );
    });
    expect(submit).not.toHaveBeenCalled();
    expect(screen.getByText('Please enter a valid amount')).toBeInTheDocument();
  });

  it('shows that a pending movement settles asynchronously, with its trace', async () => {
    movementState = {
      submission: {
        key: 'k',
        intent: { ...intent, money: { currency: 'USD', amount: '25.00' } },
        outcome: {
          id: 'm-1',
          status: 'PENDING',
          reasonCode: 'LEDGER_UNRESOLVED',
          createdAt: '',
          updatedAt: '',
        },
        traceId: '4bf92f3577b34da6a3ce929d0e0e4736',
      },
    };
    await renderPage(Page);
    expect(
      screen.getByText(/accepted and awaiting posting\./),
    ).toBeInTheDocument();
    expect(
      screen.getByText('Waiting for the ledger to confirm the posting'),
    ).toBeInTheDocument();
    expect(screen.getByText('m-1')).toBeInTheDocument();
    expect(screen.getByText(/Settlement is asynchronous/)).toBeInTheDocument();
    expect(
      screen.getByRole('link', { name: 'open in Jaeger' }),
    ).toHaveAttribute(
      'href',
      'http://localhost:16686/trace/4bf92f3577b34da6a3ce929d0e0e4736',
    );
  });

  it('offers to sign in again when the session ended', async () => {
    movementState = { signedOut: true, failure: 'Your session has ended.' };
    await renderPage(Page);
    expect(screen.getByRole('link', { name: 'Sign in again' })).toHaveAttribute(
      'href',
      '/login',
    );
  });
});

it('stops a withdrawal larger than the available balance before the review step', async () => {
  jest.mocked(AccountsAPI.getAccount).mockResolvedValue({
    success: true,
    data: { ...account(), balance: 500, availableBalance: 420 },
  });
  await act(async () => {
    render(<WithdrawPage />);
  });
  await fill('450');
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Review withdrawal' }));
  });
  expect(screen.getByRole('alert')).toHaveTextContent(
    'more than the USD 420.00 available',
  );
  expect(
    screen.queryByRole('button', { name: 'Confirm withdrawal' }),
  ).toBeNull();
  expect(submit).not.toHaveBeenCalled();
});

it('keeps a frozen account from starting a deposit', async () => {
  await renderPage(DepositPage, 'FROZEN');
  expect(
    screen.getByText(/frozen and cannot accept a deposit/),
  ).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Review deposit' })).toBeDisabled();
});
