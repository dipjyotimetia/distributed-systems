'use client';

import React, { useState, useEffect } from 'react';
import Link from 'next/link';
import { Plus, Wallet } from 'lucide-react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import PageHeader from '@/components/ui/PageHeader';
import AccountRow from '@/components/accounts/AccountRow';
import { Alert, EmptyState, LoadingPanel } from '@/components/ui/Feedback';
import { AccountsAPI, Account } from '@/lib/api/accounts';
import {
  availableFunds,
  formatMoney,
  isCreditCard,
  totalsByCurrency,
} from '@/lib/format';

// Accounts are listed in the order customers think of them: spending, saving, credit, investing.
const sections: Array<{ title: string; types: Account['accountType'][] }> = [
  { title: 'Everyday and savings', types: ['CHECKING', 'SAVINGS'] },
  { title: 'Credit', types: ['CREDIT'] },
  { title: 'Investments', types: ['INVESTMENT'] },
];

const AccountsPage: React.FC = () => {
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const fetchAccounts = async () => {
      try {
        const response = await AccountsAPI.getAccounts();

        if (response.success && response.data) {
          setAccounts(response.data);
        } else {
          setError(response.message || 'Failed to load accounts');
        }
      } catch (err) {
        console.error('Error fetching accounts:', err);
        setError('Failed to load accounts');
      } finally {
        setIsLoading(false);
      }
    };

    fetchAccounts();
  }, []);

  const open = accounts.filter(account => account.status !== 'CLOSED');
  const closed = accounts.filter(account => account.status === 'CLOSED');
  const balanceTotals = totalsByCurrency(open);
  const availableTotals = totalsByCurrency(
    // A credit limit is not the customer's money.
    open
      .filter(account => !isCreditCard(account))
      .map(account => ({
        balance: availableFunds(account),
        currency: account.currency,
      })),
  );

  return (
    <ProtectedRoute requireAuth={true}>
      <AuthenticatedLayout>
        <div className='mx-auto max-w-4xl'>
          <PageHeader
            title='Accounts'
            description='Balances update as soon as a payment or transfer posts.'
            actions={
              <Link
                href='/accounts/new'
                className='inline-flex items-center gap-2 rounded-full bg-ink px-4 py-2 text-sm font-medium text-canvas hover:bg-[#24362f] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass focus-visible:ring-offset-2'
              >
                <Plus className='h-4 w-4' aria-hidden='true' />
                Open an account
              </Link>
            }
          />

          {isLoading && (
            <div className='rounded-3xl border border-line bg-surface p-5'>
              <LoadingPanel label='Loading accounts' rows={3} />
            </div>
          )}

          {error && (
            <Alert title="We couldn't load your accounts">{error}</Alert>
          )}

          {!isLoading && !error && accounts.length === 0 && (
            <EmptyState
              title='No accounts found'
              icon={<Wallet className='h-5 w-5' aria-hidden='true' />}
              action={
                <Link
                  href='/accounts/new'
                  className='inline-flex items-center gap-2 rounded-full bg-ink px-4 py-2 text-sm font-medium text-canvas hover:bg-[#24362f]'
                >
                  <Plus className='h-4 w-4' aria-hidden='true' />
                  Create Account
                </Link>
              }
            >
              Create your first account to get started
            </EmptyState>
          )}

          {!isLoading && !error && accounts.length > 0 && (
            <>
              <section
                aria-label='Account summary'
                className='mb-6 grid gap-4 rounded-3xl bg-ink p-6 text-canvas sm:grid-cols-2'
              >
                <div>
                  <p className='text-xs font-medium uppercase tracking-[0.16em] text-[#d7b56a]'>
                    Total balance
                  </p>
                  {balanceTotals.map(([currency, total]) => (
                    <p
                      key={currency}
                      className='money mt-1 text-3xl font-semibold tracking-tight'
                    >
                      {formatMoney(total, currency)}
                    </p>
                  ))}
                </div>
                <div>
                  <p className='text-xs font-medium uppercase tracking-[0.16em] text-[#d7b56a]'>
                    Available now
                  </p>
                  {availableTotals.map(([currency, total]) => (
                    <p
                      key={currency}
                      className='money mt-1 text-3xl font-semibold tracking-tight'
                    >
                      {formatMoney(total, currency)}
                    </p>
                  ))}
                  <p className='mt-2 text-sm text-canvas/60'>
                    {open.length} open{' '}
                    {open.length === 1 ? 'account' : 'accounts'}
                  </p>
                </div>
              </section>

              {sections.map(section => {
                const items = open.filter(account =>
                  section.types.includes(account.accountType),
                );
                if (items.length === 0) return null;
                return (
                  <section
                    key={section.title}
                    aria-label={section.title}
                    className='mb-6'
                  >
                    <h2 className='mb-2 px-1 text-xs font-semibold uppercase tracking-[0.14em] text-ink/65'>
                      {section.title}
                    </h2>
                    <ul className='rounded-3xl border border-line bg-surface p-2'>
                      {items.map(account => (
                        <li key={account.id}>
                          <AccountRow account={account} />
                        </li>
                      ))}
                    </ul>
                  </section>
                );
              })}

              {closed.length > 0 && (
                <section aria-label='Closed accounts' className='mb-6'>
                  <h2 className='mb-2 px-1 text-xs font-semibold uppercase tracking-[0.14em] text-ink/65'>
                    Closed accounts
                  </h2>
                  <ul className='rounded-3xl border border-line bg-surface p-2 opacity-80'>
                    {closed.map(account => (
                      <li key={account.id}>
                        <AccountRow account={account} />
                      </li>
                    ))}
                  </ul>
                </section>
              )}
            </>
          )}
        </div>
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
};

export default AccountsPage;
