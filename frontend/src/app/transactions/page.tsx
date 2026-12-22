'use client';

import Link from 'next/link';
import React, { Suspense, useEffect, useMemo, useState } from 'react';
import { useRouter, useSearchParams } from 'next/navigation';
import { ArrowLeftRight, ListOrdered, Search, X } from 'lucide-react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import ActivityList from '@/components/activity/ActivityList';
import Button from '@/components/ui/Button';
import PageHeader from '@/components/ui/PageHeader';
import { Alert, EmptyState, LoadingPanel } from '@/components/ui/Feedback';
import { AccountsAPI, Account } from '@/lib/api/accounts';
import {
  TransactionsAPI,
  Transaction,
  TransactionCategory,
  TransactionFilters,
  TransactionSummary,
} from '@/lib/api/transactions';
import { categoryLabels, rowsFrom, transactionTitle } from '@/lib/activity';
import { accountName, maskAccount } from '@/lib/format';

const pageSize = 20;
const selectClass =
  'block w-full rounded-xl border border-line bg-surface px-3 py-2 text-base text-ink sm:text-sm focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass';

/** Files a payment under another category, which moves it on the spending page. */
function CategoryPicker({
  transaction,
  onChanged,
}: {
  transaction: Transaction;
  onChanged: (transaction: Transaction) => void;
}) {
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');

  async function change(category: TransactionCategory) {
    setSaving(true);
    setError('');
    try {
      onChanged(await TransactionsAPI.setCategory(transaction.id, category));
    } catch (failure) {
      setError((failure as Error).message);
    } finally {
      setSaving(false);
    }
  }

  return (
    <div className='text-right'>
      <select
        aria-label={`Category for ${transactionTitle(transaction)}`}
        value={transaction.category ?? 'OTHER'}
        disabled={saving}
        onChange={event => change(event.target.value as TransactionCategory)}
        className='rounded-full border border-line bg-surface px-3 py-1 text-xs text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
      >
        {Object.entries(categoryLabels)
          .filter(([code]) => code !== 'INCOME')
          .map(([code, label]) => (
            <option key={code} value={code}>
              {label}
            </option>
          ))}
      </select>
      {error && (
        <p role='alert' className='mt-1 text-xs text-red-700'>
          {error}
        </p>
      )}
    </div>
  );
}

const TransactionsPage: React.FC = () => {
  return (
    <Suspense
      fallback={
        <p className='px-6 py-12 text-ink/70' role='status'>
          Loading transactions...
        </p>
      }
    >
      <TransactionsView />
    </Suspense>
  );
};

const TransactionsView: React.FC = () => {
  const router = useRouter();
  const searchParams = useSearchParams();
  const accountParam = searchParams.get('accountId');
  const accountId =
    accountParam && /^\d+$/.test(accountParam)
      ? Number(accountParam)
      : undefined;

  const [transactions, setTransactions] = useState<Transaction[]>([]);
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [summary, setSummary] = useState<TransactionSummary | null>(null);
  const [totalPages, setTotalPages] = useState(1);
  const [page, setPage] = useState(0);
  const [filterType, setFilterType] = useState('ALL');
  const [filterStatus, setFilterStatus] = useState('ALL');
  const [searchText, setSearchText] = useState('');
  const [search, setSearch] = useState('');
  const [trackedAccountId, setTrackedAccountId] = useState(accountId);
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [cancellingId, setCancellingId] = useState<number | null>(null);
  const [cancelError, setCancelError] = useState<{
    id: number;
    message: string;
  } | null>(null);

  if (trackedAccountId !== accountId) {
    setTrackedAccountId(accountId);
    setPage(0);
    setIsLoading(true);
  }

  // Account names turn "account 101" into "Everyday account •••• 5678". The list still works
  // without them, so a failure here only falls back to the numbers.
  useEffect(() => {
    let active = true;
    void AccountsAPI.getAccounts()
      .then(response => {
        if (active && response?.success && Array.isArray(response.data))
          setAccounts(response.data);
      })
      .catch(() => undefined);
    return () => {
      active = false;
    };
  }, []);

  useEffect(() => {
    let active = true;
    const filters: TransactionFilters = {};
    if (accountId) filters.accountId = accountId;
    if (filterType !== 'ALL') filters.type = filterType as Transaction['type'];
    if (filterStatus !== 'ALL')
      filters.status = filterStatus as Transaction['status'];
    if (search) filters.description = search;

    void Promise.all([
      TransactionsAPI.getFilteredTransactions(filters, page, pageSize),
      accountId
        ? TransactionsAPI.getAccountTransactionSummary(accountId)
        : TransactionsAPI.getTransactionSummary(),
    ])
      .then(([listResponse, summaryResponse]) => {
        if (!active) return;
        if (listResponse.success) {
          const parsed = rowsFrom(listResponse.data);
          setTransactions(parsed.rows);
          setTotalPages(parsed.totalPages);
          setError(null);
        } else {
          setTransactions([]);
          setError(listResponse.message || 'Failed to load transactions');
        }
        setSummary(
          summaryResponse.success && summaryResponse.data
            ? summaryResponse.data
            : null,
        );
        setIsLoading(false);
      })
      .catch(() => {
        if (!active) return;
        setTransactions([]);
        setError('Failed to load transactions');
        setIsLoading(false);
      });

    return () => {
      active = false;
    };
  }, [accountId, filterStatus, filterType, page, search]);

  const byId = useMemo(
    () => new Map(accounts.map(account => [account.id, account])),
    [accounts],
  );
  const ownAccountIds = useMemo(
    () => new Set(accounts.map(account => account.id)),
    [accounts],
  );
  const scopedAccount = accountId ? byId.get(accountId) : undefined;

  const label = (id: number) => {
    const account = byId.get(id);
    return account
      ? `${accountName(account)} ${maskAccount(account.accountNumber)}`
      : `account ${id}`;
  };

  const references = (transaction: Transaction) => {
    const parts: string[] = [];
    if (transaction.fromAccountId)
      parts.push(`From ${label(transaction.fromAccountId)}`);
    if (transaction.toAccountId)
      parts.push(`To ${label(transaction.toAccountId)}`);
    return parts.join(' · ');
  };

  const currencyFor = (transaction: Transaction) =>
    byId.get(transaction.fromAccountId ?? transaction.toAccountId ?? -1)
      ?.currency;

  const cancel = async (transactionId: number) => {
    setCancellingId(transactionId);
    setCancelError(null);
    const response = await TransactionsAPI.cancelTransaction(transactionId);
    setCancellingId(null);
    if (response.success && response.data) {
      setTransactions(current =>
        current.map(item =>
          item.id === transactionId ? (response.data as Transaction) : item,
        ),
      );
      const summaryResponse = accountId
        ? await TransactionsAPI.getAccountTransactionSummary(accountId)
        : await TransactionsAPI.getTransactionSummary();
      if (summaryResponse.success && summaryResponse.data)
        setSummary(summaryResponse.data);
      return;
    }
    setCancelError({
      id: transactionId,
      message: response.message || 'This transaction could not be cancelled.',
    });
  };

  const resetPage = () => {
    setPage(0);
    setIsLoading(true);
  };

  const filtersActive =
    filterType !== 'ALL' ||
    filterStatus !== 'ALL' ||
    accountId !== undefined ||
    search !== '';

  const clearFilters = () => {
    setFilterType('ALL');
    setFilterStatus('ALL');
    setSearch('');
    setSearchText('');
    resetPage();
    if (accountId) router.push('/transactions');
  };

  return (
    <ProtectedRoute requireAuth={true}>
      <AuthenticatedLayout>
        <div className='mx-auto max-w-4xl'>
          <PageHeader
            title='Activity'
            description='Everything that has moved in and out of your accounts, newest first.'
            actions={
              <Button onClick={() => router.push('/accounts')}>
                <ArrowLeftRight className='mr-2 h-4 w-4' aria-hidden='true' />
                Move money
              </Button>
            }
          />

          <section
            aria-label='Filters'
            className='mb-4 rounded-3xl border border-line bg-surface p-4'
          >
            <form
              role='search'
              className='relative'
              onSubmit={event => {
                event.preventDefault();
                setSearch(searchText.trim());
                resetPage();
              }}
            >
              <label htmlFor='activity-search' className='sr-only'>
                Search activity
              </label>
              <Search
                className='pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-ink/65'
                aria-hidden='true'
              />
              <input
                id='activity-search'
                type='search'
                value={searchText}
                onChange={event => {
                  setSearchText(event.target.value);
                  // Emptying the box shows everything again without another Enter.
                  if (event.target.value === '' && search !== '') {
                    setSearch('');
                    resetPage();
                  }
                }}
                placeholder='Search by description'
                className='block w-full rounded-full border border-line bg-canvas/60 py-2.5 pl-9 pr-4 text-base text-ink sm:text-sm placeholder:text-ink/45 focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
              />
            </form>
            <div className='mt-3 grid grid-cols-2 gap-3 sm:grid-cols-[1fr_1fr_auto] sm:items-end'>
              <div>
                <label
                  htmlFor='transaction-type'
                  className='mb-1 block text-xs font-medium text-ink/70'
                >
                  Transaction type
                </label>
                <select
                  id='transaction-type'
                  value={filterType}
                  onChange={event => {
                    setFilterType(event.target.value);
                    resetPage();
                  }}
                  className={selectClass}
                >
                  <option value='ALL'>All types</option>
                  <option value='DEPOSIT'>Deposits</option>
                  <option value='WITHDRAWAL'>Withdrawals</option>
                  <option value='TRANSFER'>Transfers</option>
                </select>
              </div>
              <div>
                <label
                  htmlFor='transaction-status'
                  className='mb-1 block text-xs font-medium text-ink/70'
                >
                  Status
                </label>
                <select
                  id='transaction-status'
                  value={filterStatus}
                  onChange={event => {
                    setFilterStatus(event.target.value);
                    resetPage();
                  }}
                  className={selectClass}
                >
                  <option value='ALL'>All statuses</option>
                  <option value='COMPLETED'>Completed</option>
                  <option value='PENDING'>Pending</option>
                  <option value='HELD'>Under review</option>
                  <option value='FAILED'>Unsuccessful</option>
                  <option value='CANCELLED'>Cancelled</option>
                </select>
              </div>
              {filtersActive && (
                <button
                  type='button'
                  onClick={clearFilters}
                  className='col-span-2 inline-flex items-center justify-center gap-1 rounded-full px-3 py-2 text-sm font-medium text-brass hover:bg-[#f6f1e6] hover:text-ink sm:col-span-1'
                >
                  <X className='h-4 w-4' aria-hidden='true' />
                  Clear filters
                </button>
              )}
            </div>
            {accountId && (
              <p className='mt-3 text-sm text-ink/70'>
                Showing{' '}
                {scopedAccount
                  ? `${accountName(scopedAccount)} ${maskAccount(scopedAccount.accountNumber)}`
                  : `account ${accountId}`}
                .{' '}
                <Link
                  href='/transactions'
                  className='font-medium text-brass hover:text-ink'
                >
                  Clear account filter
                </Link>
              </p>
            )}
          </section>

          {summary && !isLoading && !error && (
            <ul
              aria-label='Summary'
              className='mb-4 flex flex-wrap gap-2 text-xs'
            >
              <li className='rounded-full bg-surface px-3 py-1.5 ring-1 ring-line'>
                <span className='font-semibold text-ink'>
                  {summary.totalTransactions}
                </span>{' '}
                <span className='text-ink/70'>
                  {summary.totalTransactions === 1
                    ? 'transaction'
                    : 'transactions'}
                </span>
              </li>
              <li className='rounded-full bg-surface px-3 py-1.5 ring-1 ring-line'>
                <span className='font-semibold text-ink'>
                  {summary.totalDeposits}
                </span>{' '}
                <span className='text-ink/70'>
                  {summary.totalDeposits === 1 ? 'deposit' : 'deposits'}
                </span>
              </li>
              <li className='rounded-full bg-surface px-3 py-1.5 ring-1 ring-line'>
                <span className='font-semibold text-ink'>
                  {summary.totalWithdrawals}
                </span>{' '}
                <span className='text-ink/70'>
                  {summary.totalWithdrawals === 1
                    ? 'withdrawal'
                    : 'withdrawals'}
                </span>
              </li>
              {summary.pendingTransactions > 0 && (
                <li className='rounded-full bg-amber-50 px-3 py-1.5 text-amber-900 ring-1 ring-amber-600/20'>
                  <span className='font-semibold'>
                    {summary.pendingTransactions}
                  </span>{' '}
                  pending
                </li>
              )}
              {summary.failedTransactions > 0 && (
                <li className='rounded-full bg-red-50 px-3 py-1.5 text-red-800 ring-1 ring-red-600/20'>
                  <span className='font-semibold'>
                    {summary.failedTransactions}
                  </span>{' '}
                  unsuccessful
                </li>
              )}
            </ul>
          )}

          {error && (
            <Alert title="We couldn't load your activity">{error}</Alert>
          )}

          <section
            aria-label='Transactions'
            className='rounded-3xl border border-line bg-surface p-5'
          >
            {isLoading ? (
              <LoadingPanel label='Loading transactions...' rows={6} />
            ) : !error && transactions.length === 0 ? (
              <EmptyState
                title='No transactions found'
                icon={<ListOrdered className='h-5 w-5' aria-hidden='true' />}
                action={
                  filtersActive ? (
                    <Button variant='outline' onClick={clearFilters}>
                      Clear filters
                    </Button>
                  ) : (
                    <Button onClick={() => router.push('/accounts')}>
                      Move money
                    </Button>
                  )
                }
              >
                {filtersActive
                  ? 'No transactions match your current filters.'
                  : 'Move money from an account to get started.'}
              </EmptyState>
            ) : (
              <ActivityList
                transactions={transactions}
                accountId={accountId}
                ownAccountIds={ownAccountIds}
                currencyFor={currencyFor}
                renderDetails={transaction => (
                  <>
                    {references(transaction) && (
                      <p className='mt-1 text-xs text-ink/65'>
                        {references(transaction)}
                      </p>
                    )}
                    {cancelError?.id === transaction.id && (
                      <p role='alert' className='mt-2 text-sm text-red-700'>
                        {cancelError.message}
                      </p>
                    )}
                  </>
                )}
                renderActions={transaction => {
                  const action =
                    transaction.status === 'PENDING' ? (
                      <Button
                        size='sm'
                        variant='outline'
                        isLoading={cancellingId === transaction.id}
                        onClick={() => cancel(transaction.id)}
                      >
                        Cancel
                      </Button>
                    ) : transaction.type === 'TRANSFER' &&
                      transaction.status === 'COMPLETED' ? (
                      <Link
                        className='text-sm font-medium text-brass underline hover:text-ink'
                        href={`/disputes?transferId=${transaction.id}`}
                      >
                        Dispute transfer
                      </Link>
                    ) : null;
                  return (
                    <>
                      {transaction.type === 'WITHDRAWAL' &&
                        transaction.status === 'COMPLETED' && (
                          <CategoryPicker
                            transaction={transaction}
                            onChanged={updated =>
                              setTransactions(current =>
                                current.map(item =>
                                  item.id === updated.id ? updated : item,
                                ),
                              )
                            }
                          />
                        )}
                      {action}
                    </>
                  );
                }}
              />
            )}
          </section>

          {!isLoading && !error && totalPages > 1 && (
            <nav
              className='mt-4 flex items-center justify-between gap-3'
              aria-label='Transaction pages'
            >
              <Button
                variant='outline'
                size='sm'
                disabled={page === 0}
                onClick={() => {
                  setIsLoading(true);
                  setPage(current => current - 1);
                }}
              >
                Previous
              </Button>
              <span className='text-sm text-ink/70'>
                Page {page + 1} of {totalPages}
              </span>
              <Button
                variant='outline'
                size='sm'
                disabled={page + 1 >= totalPages}
                onClick={() => {
                  setIsLoading(true);
                  setPage(current => current + 1);
                }}
              >
                Next
              </Button>
            </nav>
          )}

          <p className='mt-6 text-sm text-ink/70'>
            Don&apos;t recognise a transfer?{' '}
            <Link
              className='font-medium text-brass underline hover:text-ink'
              href='/disputes'
            >
              View transfer disputes
            </Link>
          </p>
        </div>
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
};

export default TransactionsPage;
