'use client';

import React, { useEffect, useMemo, useState } from 'react';
import Link from 'next/link';
import {
  ArrowLeftRight,
  CreditCard,
  Plus,
  PlusCircle,
  Send,
  Wallet,
} from 'lucide-react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import ActivityList from '@/components/activity/ActivityList';
import AccountRow from '@/components/accounts/AccountRow';
import {
  Alert,
  EmptyState,
  LoadingPanel,
  Skeleton,
} from '@/components/ui/Feedback';
import { useAuth } from '@/lib/auth/context';
import { AccountsAPI, Account } from '@/lib/api/accounts';
import { TransactionsAPI, Transaction } from '@/lib/api/transactions';
import {
  availableFunds,
  isCreditCard,
  DEFAULT_CURRENCY,
  formatMoney,
  greeting,
  LOCALE,
} from '@/lib/format';

/** The account money usually moves from: an active everyday account, AUD first. */
function everydayAccount(accounts: Account[]) {
  const active = accounts.filter(
    account => account.status === 'ACTIVE' && !isCreditCard(account),
  );
  return (
    active.find(
      account =>
        account.accountType === 'CHECKING' &&
        account.currency === DEFAULT_CURRENCY,
    ) ??
    active.find(account => account.accountType === 'CHECKING') ??
    active[0]
  );
}

/** The customer's own money per currency, AUD first. Credit cards are left out: a limit is not money they have. */
function positions(accounts: Account[]) {
  const totals = new Map<string, { available: number; balance: number }>();
  for (const account of accounts) {
    if (account.status === 'CLOSED' || isCreditCard(account)) continue;
    const currency = account.currency || DEFAULT_CURRENCY;
    const current = totals.get(currency) ?? { available: 0, balance: 0 };
    current.available += availableFunds(account);
    current.balance += account.balance;
    totals.set(currency, current);
  }
  return [...totals.entries()].sort(([a], [b]) =>
    a === b
      ? 0
      : a === DEFAULT_CURRENCY
        ? -1
        : b === DEFAULT_CURRENCY
          ? 1
          : a.localeCompare(b),
  );
}

function QuickAction({
  href,
  label,
  icon: Icon,
  disabled = false,
}: {
  href: string;
  label: string;
  icon: typeof Send;
  disabled?: boolean;
}) {
  return (
    <Link
      href={href}
      aria-disabled={disabled}
      tabIndex={disabled ? -1 : undefined}
      className={`flex flex-col items-center gap-2 rounded-2xl px-2 py-3 text-center text-xs font-medium text-canvas transition-colors hover:bg-white/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#d7b56a] sm:text-sm ${
        disabled ? 'pointer-events-none opacity-40' : ''
      }`}
    >
      <span className='flex h-11 w-11 items-center justify-center rounded-full bg-[#d7b56a] text-ink'>
        <Icon className='h-5 w-5' strokeWidth={1.9} aria-hidden='true' />
      </span>
      {label}
    </Link>
  );
}

const DashboardPage: React.FC = () => {
  const { user } = useAuth();
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [transactions, setTransactions] = useState<Transaction[]>([]);
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [transactionsError, setTransactionsError] = useState<string | null>(
    null,
  );
  const [now] = useState(() => new Date());

  useEffect(() => {
    let active = true;

    const load = async () => {
      setIsLoading(true);
      setError(null);
      setTransactionsError(null);

      const [accountsResponse, transactionsResponse] = await Promise.all([
        AccountsAPI.getAccounts(),
        TransactionsAPI.getRecentTransactions(8),
      ]);

      if (!active) return;

      if (accountsResponse.success && Array.isArray(accountsResponse.data)) {
        setAccounts(accountsResponse.data);
      } else {
        setError(accountsResponse.message || 'Failed to load accounts');
      }

      if (
        transactionsResponse.success &&
        Array.isArray(transactionsResponse.data)
      ) {
        setTransactions(transactionsResponse.data);
      } else if (!transactionsResponse.success) {
        setTransactionsError(
          transactionsResponse.message || 'Failed to load recent transactions',
        );
      }

      setIsLoading(false);
    };

    load();
    return () => {
      active = false;
    };
  }, []);

  const everyday = useMemo(() => everydayAccount(accounts), [accounts]);
  const totals = useMemo(() => positions(accounts), [accounts]);
  const currencyOf = useMemo(
    () => new Map(accounts.map(account => [account.id, account.currency])),
    [accounts],
  );
  const ownAccountIds = useMemo(
    () => new Set(accounts.map(account => account.id)),
    [accounts],
  );
  const openCount = accounts.filter(
    account => account.status !== 'CLOSED' && !isCreditCard(account),
  ).length;
  const transferHref = everyday
    ? `/accounts/${everyday.id}/transfer`
    : '/accounts';
  const depositHref = everyday
    ? `/accounts/${everyday.id}/deposit`
    : '/accounts';
  const today = now.toLocaleDateString(LOCALE, {
    weekday: 'long',
    day: 'numeric',
    month: 'long',
  });

  return (
    <ProtectedRoute requireAuth={true}>
      <AuthenticatedLayout>
        <div className='mx-auto max-w-6xl'>
          <div className='flex flex-col gap-1'>
            <p className='text-sm text-ink/65'>{today}</p>
            <h1 className='text-2xl font-semibold tracking-tight text-ink sm:text-3xl'>
              {greeting(now)}
              {user
                ? `, ${user.legalName?.trim().split(/\s+/)[0] || user.username}`
                : ''}
            </h1>
          </div>

          {error && (
            <Alert className='mt-6' title="We couldn't load your accounts">
              {error}
            </Alert>
          )}

          <section
            aria-labelledby='position-heading'
            className='mt-6 overflow-hidden rounded-3xl bg-ink text-canvas'
          >
            <div className='p-6 sm:p-8'>
              <h2
                id='position-heading'
                className='text-xs font-medium uppercase tracking-[0.18em] text-[#d7b56a]'
              >
                Available to spend
              </h2>
              {isLoading ? (
                <div className='mt-3 space-y-2' role='status'>
                  <span className='sr-only'>Loading balances</span>
                  <Skeleton className='h-11 w-64 bg-white/10' />
                  <Skeleton className='h-4 w-48 bg-white/10' />
                </div>
              ) : (
                <ul className='mt-3 space-y-3'>
                  {(totals.length
                    ? totals
                    : [
                        [
                          DEFAULT_CURRENCY,
                          { available: 0, balance: 0 },
                        ] as const,
                      ]
                  ).map(([currency, total]) => (
                    <li key={currency}>
                      <p className='money text-4xl font-semibold tracking-tight sm:text-5xl'>
                        {formatMoney(total.available, currency)}
                      </p>
                      {total.balance !== total.available && (
                        <p className='mt-1 text-sm text-canvas/70'>
                          Balance{' '}
                          <span className='money'>
                            {formatMoney(total.balance, currency)}
                          </span>
                          {' · '}On hold{' '}
                          <span className='money'>
                            {formatMoney(
                              total.balance - total.available,
                              currency,
                            )}
                          </span>
                        </p>
                      )}
                    </li>
                  ))}
                </ul>
              )}
              <p className='mt-3 text-sm text-canvas/60'>
                {openCount > 0
                  ? `Across ${openCount} Apex ${openCount === 1 ? 'account' : 'accounts'}`
                  : 'Across your Apex accounts'}
              </p>
            </div>
            <nav
              aria-label='Quick actions'
              className='grid grid-cols-4 gap-1 border-t border-white/10 bg-white/[0.03] px-3 py-3 sm:px-6'
            >
              <QuickAction
                href={transferHref}
                label='Transfer'
                icon={ArrowLeftRight}
                disabled={!isLoading && !everyday}
              />
              <QuickAction href='/payments' label='Pay someone' icon={Send} />
              <QuickAction
                href={depositHref}
                label='Deposit'
                icon={PlusCircle}
                disabled={!isLoading && !everyday}
              />
              <QuickAction href='/cards' label='Cards' icon={CreditCard} />
            </nav>
          </section>

          <div className='mt-8 grid gap-6 lg:grid-cols-2'>
            <section
              aria-labelledby='accounts-heading'
              className='min-w-0 rounded-3xl border border-line bg-surface p-4 sm:p-5'
            >
              <div className='mb-2 flex items-center justify-between px-3'>
                <h2
                  id='accounts-heading'
                  className='text-base font-semibold text-ink'
                >
                  Your accounts
                </h2>
                <Link
                  href='/accounts'
                  className='text-sm font-medium text-brass hover:text-ink'
                >
                  View all
                </Link>
              </div>

              {isLoading ? (
                <div className='px-3 py-2'>
                  <LoadingPanel label='Loading accounts' rows={3} />
                </div>
              ) : accounts.length === 0 && !error ? (
                <EmptyState
                  title='Open your first account'
                  icon={<Wallet className='h-5 w-5' aria-hidden='true' />}
                  action={
                    <Link
                      href='/accounts/new'
                      className='inline-flex items-center gap-2 rounded-full bg-ink px-4 py-2 text-sm font-medium text-canvas hover:bg-[#24362f]'
                    >
                      <Plus className='h-4 w-4' aria-hidden='true' />
                      Open an account
                    </Link>
                  }
                >
                  An everyday account takes a minute to open and comes with a
                  debit card.
                </EmptyState>
              ) : (
                <>
                  <ul>
                    {accounts.map(account => (
                      <li key={account.id}>
                        <AccountRow account={account} />
                      </li>
                    ))}
                  </ul>
                  <Link
                    href='/accounts/new'
                    className='mt-2 flex items-center gap-2 rounded-2xl px-3 py-2.5 text-sm font-medium text-brass hover:bg-[#f6f1e6] hover:text-ink'
                  >
                    <Plus className='h-4 w-4' aria-hidden='true' />
                    Open another account
                  </Link>
                </>
              )}
            </section>

            <section
              aria-labelledby='activity-heading'
              className='min-w-0 rounded-3xl border border-line bg-surface p-5'
            >
              <div className='mb-2 flex items-center justify-between'>
                <h2
                  id='activity-heading'
                  className='text-base font-semibold text-ink'
                >
                  Recent activity
                </h2>
                <span className='flex gap-4'>
                  <Link
                    href='/spending'
                    className='text-sm font-medium text-brass hover:text-ink'
                  >
                    Spending
                  </Link>
                  <Link
                    href='/transactions'
                    className='text-sm font-medium text-brass hover:text-ink'
                  >
                    See all activity
                  </Link>
                </span>
              </div>

              {isLoading ? (
                <LoadingPanel label='Loading recent activity' rows={4} />
              ) : transactionsError ? (
                <Alert>{transactionsError}</Alert>
              ) : transactions.length === 0 ? (
                <p className='py-8 text-center text-sm text-ink/65'>
                  Nothing here yet. Your deposits, payments and transfers will
                  show up here.
                </p>
              ) : (
                <ActivityList
                  transactions={transactions}
                  ownAccountIds={ownAccountIds}
                  currencyFor={transaction =>
                    currencyOf.get(
                      transaction.fromAccountId ??
                        transaction.toAccountId ??
                        -1,
                    )
                  }
                />
              )}
            </section>
          </div>
        </div>
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
};

export default DashboardPage;
