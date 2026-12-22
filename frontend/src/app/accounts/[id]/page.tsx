'use client';

import StatementJobs from '@/components/accounts/StatementJobs';
import PeriodStatements from '@/components/accounts/PeriodStatements';
import CreditCardPanel from '@/components/accounts/CreditCardPanel';
import React, { useState, useEffect } from 'react';
import { useParams } from 'next/navigation';
import Link from 'next/link';
import {
  ArrowDownToLine,
  ArrowLeft,
  ArrowLeftRight,
  ArrowUpFromLine,
  Check,
  Copy,
  ListOrdered,
  Pencil,
  Send,
} from 'lucide-react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import ActivityList from '@/components/activity/ActivityList';
import { AccountIcon } from '@/components/accounts/AccountRow';
import Button from '@/components/ui/Button';
import Input from '@/components/ui/Input';
import StatusPill from '@/components/ui/StatusPill';
import { Alert, LoadingPanel, Skeleton } from '@/components/ui/Feedback';
import { AccountsAPI, Account } from '@/lib/api/accounts';
import { TransactionsAPI, Transaction } from '@/lib/api/transactions';
import { rowsFrom } from '@/lib/activity';
import {
  accountKind,
  accountName,
  availableFunds,
  formatBsb,
  formatDate,
  formatMoney,
  isCreditCard,
} from '@/lib/format';

function CopyNumber({ value, label }: { value: string; label: string }) {
  const [copied, setCopied] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(value.replace(/\s/g, ''));
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      setCopied(false);
    }
  };
  return (
    <button
      type='button'
      onClick={copy}
      className='inline-flex items-center gap-1 rounded-full px-2 py-1 text-xs font-medium text-canvas/80 hover:bg-white/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#d7b56a]'
    >
      {copied ? (
        <Check className='h-3.5 w-3.5' aria-hidden='true' />
      ) : (
        <Copy className='h-3.5 w-3.5' aria-hidden='true' />
      )}
      {copied ? 'Copied' : label}
    </button>
  );
}

/** Lets the customer name the account, or go back to its product name by leaving it blank. */
function RenameAccount({
  account,
  onRenamed,
}: {
  account: Account;
  onRenamed: (account: Account) => void;
}) {
  const [editing, setEditing] = useState(false);
  const [name, setName] = useState('');
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');

  async function save(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setSaving(true);
    setError('');
    try {
      onRenamed(await AccountsAPI.setNickname(account.id, name.trim() || null));
      setEditing(false);
    } catch (failure) {
      setError((failure as Error).message);
    } finally {
      setSaving(false);
    }
  }

  if (!editing) {
    return (
      <button
        type='button'
        onClick={() => {
          setName(account.nickname ?? '');
          setError('');
          setEditing(true);
        }}
        className='inline-flex items-center gap-1 text-sm font-medium text-brass hover:text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
      >
        <Pencil className='h-3.5 w-3.5' aria-hidden='true' />
        Rename
      </button>
    );
  }
  return (
    <form onSubmit={save} className='mt-3 w-full space-y-3'>
      <Input
        label='Account name'
        value={name}
        maxLength={40}
        onChange={event => setName(event.target.value)}
        placeholder={accountKind(account)}
        helperText='Only you see this name.'
        error={error || undefined}
      />
      <div className='flex gap-3'>
        <Button type='submit' size='sm' isLoading={saving}>
          Save name
        </Button>
        <Button
          type='button'
          size='sm'
          variant='outline'
          onClick={() => setEditing(false)}
        >
          Cancel
        </Button>
      </div>
    </form>
  );
}

function ActionLink({
  href,
  label,
  icon: Icon,
  disabled,
}: {
  href: string;
  label: string;
  icon: typeof ArrowLeftRight;
  disabled: boolean;
}) {
  return (
    <Link
      href={href}
      aria-disabled={disabled}
      tabIndex={disabled ? -1 : undefined}
      className={`flex flex-col items-center gap-2 rounded-2xl px-2 py-3 text-center text-sm font-medium text-ink hover:bg-[#f6f1e6] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass ${
        disabled ? 'pointer-events-none opacity-40' : ''
      }`}
    >
      <span className='flex h-11 w-11 items-center justify-center rounded-full bg-ink text-[#d7b56a]'>
        <Icon className='h-5 w-5' strokeWidth={1.9} aria-hidden='true' />
      </span>
      {label}
    </Link>
  );
}

const AccountDetailsPage: React.FC = () => {
  const params = useParams();
  const [account, setAccount] = useState<Account | null>(null);
  const [transactions, setTransactions] = useState<Transaction[]>([]);
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [transactionsLoading, setTransactionsLoading] = useState(true);
  const [transactionsError, setTransactionsError] = useState<string | null>(
    null,
  );
  const [actionError, setActionError] = useState<string | null>(null);
  const [pendingAction, setPendingAction] = useState<
    'freeze' | 'unfreeze' | 'close' | null
  >(null);
  const [confirmClose, setConfirmClose] = useState(false);

  const accountId = params.id as string;

  useEffect(() => {
    const fetchAccountDetails = async () => {
      try {
        setIsLoading(true);
        setError(null);
        const response = await AccountsAPI.getAccount(parseInt(accountId, 10));
        if (response.success && response.data) {
          setAccount(response.data);
        } else {
          setError(response.message || 'Failed to load account details');
        }
      } catch {
        setError('Failed to load account details');
      } finally {
        setIsLoading(false);
      }
    };

    const fetchAccountTransactions = async () => {
      try {
        setTransactionsLoading(true);
        setTransactionsError(null);
        const response = await TransactionsAPI.getAccountTransactions(
          parseInt(accountId, 10),
          0,
          20,
        );
        if (response.success) {
          // Filtered by account, transactions-service answers with a page, not an array.
          setTransactions(rowsFrom(response.data).rows);
        } else {
          setTransactionsError(
            response.message || 'Recent activity could not be loaded.',
          );
        }
      } catch {
        setTransactionsError('Recent activity could not be loaded.');
      } finally {
        setTransactionsLoading(false);
      }
    };

    if (accountId) {
      fetchAccountDetails();
      fetchAccountTransactions();
    }
  }, [accountId]);

  const runStatusChange = async (action: 'freeze' | 'unfreeze' | 'close') => {
    if (!account) return;
    setPendingAction(action);
    setActionError(null);
    const request =
      action === 'freeze'
        ? AccountsAPI.freezeAccount(account.id)
        : action === 'unfreeze'
          ? AccountsAPI.unfreezeAccount(account.id)
          : AccountsAPI.closeAccount(account.id);
    const response = await request;
    setPendingAction(null);
    setConfirmClose(false);
    if (response.success && response.data) {
      setAccount(response.data);
      return;
    }
    setActionError(response.message || 'The account could not be updated.');
  };

  if (isLoading) {
    return (
      <ProtectedRoute requireAuth={true}>
        <AuthenticatedLayout>
          <div
            className='mx-auto max-w-5xl space-y-6'
            role='status'
            aria-live='polite'
          >
            <span className='sr-only'>Loading account details...</span>
            <Skeleton className='h-4 w-32' />
            <Skeleton className='h-56 w-full rounded-3xl' />
            <Skeleton className='h-64 w-full rounded-3xl' />
          </div>
        </AuthenticatedLayout>
      </ProtectedRoute>
    );
  }

  if (error || !account) {
    return (
      <ProtectedRoute requireAuth={true}>
        <AuthenticatedLayout>
          <div className='mx-auto max-w-lg py-16 text-center'>
            <h1 className='text-lg font-medium text-ink'>
              {error || 'Account not found'}
            </h1>
            <p className='mt-2 text-ink/70'>
              The account you&apos;re looking for doesn&apos;t exist or you
              don&apos;t have permission to view it.
            </p>
            <Link
              href='/accounts'
              className='mt-6 inline-flex rounded-full bg-ink px-4 py-2 text-sm font-medium text-canvas'
            >
              Back to Accounts
            </Link>
          </div>
        </AuthenticatedLayout>
      </ProtectedRoute>
    );
  }

  const canMove = account.status === 'ACTIVE';
  const canClose = account.balance === 0 && account.status !== 'CLOSED';
  const available = availableFunds(account);
  const held =
    typeof account.heldAmount === 'number'
      ? account.heldAmount
      : account.balance - available;
  const name = accountName(account);
  const card = isCreditCard(account);

  return (
    <ProtectedRoute requireAuth={true}>
      <AuthenticatedLayout>
        <div className='mx-auto max-w-5xl'>
          <Link
            href='/accounts'
            className='mb-4 inline-flex items-center gap-1.5 text-sm font-medium text-ink/70 hover:text-ink'
          >
            <ArrowLeft className='h-4 w-4' aria-hidden='true' />
            Back to Accounts
          </Link>

          <section
            aria-labelledby='account-heading'
            className='overflow-hidden rounded-3xl bg-ink text-canvas'
          >
            <div className='p-6 sm:p-8'>
              <div className='flex flex-wrap items-start justify-between gap-4'>
                <div className='flex items-center gap-3'>
                  <AccountIcon
                    accountType={account.accountType}
                    className='bg-white/10! text-[#d7b56a]!'
                  />
                  <div>
                    <h1
                      id='account-heading'
                      className='text-xl font-semibold tracking-tight'
                    >
                      {name}
                    </h1>
                    <p className='text-sm text-canvas/65'>
                      {name !== accountKind(account)
                        ? `${accountKind(account)} · `
                        : ''}
                      {account.currency}
                    </p>
                  </div>
                </div>
                {account.status !== 'ACTIVE' && (
                  <StatusPill status={account.status} />
                )}
              </div>

              <div className='mt-6 grid gap-6 sm:grid-cols-[1.3fr_1fr] sm:items-end'>
                <div>
                  <p className='text-xs font-medium uppercase tracking-[0.16em] text-[#d7b56a]'>
                    {card ? 'Available credit' : 'Available'}
                  </p>
                  <p className='money mt-1 text-4xl font-semibold tracking-tight sm:text-5xl'>
                    {formatMoney(available, account.currency)}
                  </p>
                  <p className='mt-2 text-sm text-canvas/70'>
                    {card ? 'You owe ' : 'Current balance '}
                    <span className='money'>
                      {formatMoney(
                        card ? Math.max(0, -account.balance) : account.balance,
                        account.currency,
                      )}
                    </span>
                    {card && (
                      <>
                        {' of your '}
                        <span className='money'>
                          {formatMoney(
                            account.creditLimit ?? 0,
                            account.currency,
                          )}
                        </span>
                        {' limit'}
                      </>
                    )}
                    {held > 0 && (
                      <>
                        {' · '}On hold{' '}
                        <span className='money'>
                          {formatMoney(held, account.currency)}
                        </span>
                      </>
                    )}
                  </p>
                </div>
                <div className='flex flex-wrap gap-x-8 gap-y-3 rounded-2xl bg-white/5 p-4'>
                  {account.bsb && (
                    <div>
                      <p className='text-xs uppercase tracking-[0.14em] text-canvas/65'>
                        BSB
                      </p>
                      <p className='money mt-1 font-mono text-lg'>
                        {formatBsb(account.bsb)}
                      </p>
                      <CopyNumber value={account.bsb} label='Copy BSB' />
                    </div>
                  )}
                  <div>
                    <p className='text-xs uppercase tracking-[0.14em] text-canvas/65'>
                      Account number
                    </p>
                    <p className='money mt-1 font-mono text-lg'>
                      {account.accountNumber}
                    </p>
                    <CopyNumber
                      value={account.accountNumber}
                      label='Copy account number'
                    />
                  </div>
                </div>
              </div>
            </div>
            {account.status === 'FROZEN' && (
              <p className='border-t border-white/10 bg-sky-900/40 px-6 py-3 text-sm text-canvas sm:px-8'>
                This account is frozen. Payments, transfers and withdrawals are
                paused until you unfreeze it.
              </p>
            )}
          </section>

          {!card && (
            <nav
              aria-label='Account actions'
              className='mt-4 grid grid-cols-3 gap-1 rounded-3xl border border-line bg-surface p-2 sm:grid-cols-5'
            >
              <ActionLink
                href={`/accounts/${account.id}/transfer`}
                label='Transfer money'
                icon={ArrowLeftRight}
                disabled={!canMove}
              />
              <ActionLink
                href={`/payments?from=${account.id}`}
                label='Pay someone'
                icon={Send}
                disabled={!canMove || account.currency !== 'AUD'}
              />
              <ActionLink
                href={`/accounts/${account.id}/deposit`}
                label='Make deposit'
                icon={ArrowDownToLine}
                disabled={!canMove}
              />
              <ActionLink
                href={`/accounts/${account.id}/withdraw`}
                label='Withdraw funds'
                icon={ArrowUpFromLine}
                disabled={!canMove}
              />
              <ActionLink
                href={`/transactions?accountId=${account.id}`}
                label='All activity'
                icon={ListOrdered}
                disabled={false}
              />
            </nav>
          )}

          <div className='mt-6 grid gap-6 lg:grid-cols-[1.4fr_1fr]'>
            {card ? (
              <CreditCardPanel accountId={account.id} />
            ) : (
              <section
                aria-labelledby='recent-heading'
                className='rounded-3xl border border-line bg-surface p-5'
              >
                <div className='mb-2 flex items-center justify-between'>
                  <h2
                    id='recent-heading'
                    className='text-base font-semibold text-ink'
                  >
                    Recent transactions
                  </h2>
                  <Link
                    href={`/transactions?accountId=${account.id}`}
                    className='text-sm font-medium text-brass hover:text-ink'
                  >
                    View all
                  </Link>
                </div>

                {transactionsLoading ? (
                  <LoadingPanel label='Loading transactions...' rows={4} />
                ) : transactionsError ? (
                  <Alert>{transactionsError}</Alert>
                ) : transactions.length === 0 ? (
                  <div className='py-10 text-center'>
                    <h3 className='text-base font-medium text-ink'>
                      No transactions yet
                    </h3>
                    <p className='mt-1 text-sm text-ink/70'>
                      This account has no transaction history.
                    </p>
                    {canMove && (
                      <Link
                        href={`/accounts/${account.id}/deposit`}
                        className='mt-4 inline-flex rounded-full bg-ink px-4 py-2 text-sm font-medium text-canvas'
                      >
                        Make a deposit
                      </Link>
                    )}
                  </div>
                ) : (
                  <>
                    <ActivityList
                      transactions={transactions.slice(0, 8)}
                      accountId={account.id}
                      fallbackCurrency={account.currency}
                    />
                    {transactions.length > 8 && (
                      <Link
                        href={`/transactions?accountId=${account.id}`}
                        className='mt-3 block rounded-2xl bg-[#f6f1e6] px-4 py-3 text-center text-sm font-medium text-brass hover:text-ink'
                      >
                        View {transactions.length - 8} more transactions
                      </Link>
                    )}
                  </>
                )}
              </section>
            )}

            <div className='space-y-6'>
              <section
                aria-labelledby='details-heading'
                className='rounded-3xl border border-line bg-surface p-5'
              >
                <div className='flex flex-wrap items-center justify-between gap-2'>
                  <h2
                    id='details-heading'
                    className='text-base font-semibold text-ink'
                  >
                    Account details
                  </h2>
                  {account.status !== 'CLOSED' && (
                    <RenameAccount account={account} onRenamed={setAccount} />
                  )}
                </div>
                <dl className='mt-3 divide-y divide-line text-sm'>
                  <div className='flex justify-between gap-4 py-2.5'>
                    <dt className='text-ink/65'>Account type</dt>
                    <dd className='font-medium text-ink'>
                      {accountKind(account)}
                    </dd>
                  </div>
                  <div className='flex justify-between gap-4 py-2.5'>
                    <dt className='text-ink/65'>Currency</dt>
                    <dd className='font-medium text-ink'>{account.currency}</dd>
                  </div>
                  <div className='flex justify-between gap-4 py-2.5'>
                    <dt className='text-ink/65'>Status</dt>
                    <dd>
                      <StatusPill status={account.status} />
                    </dd>
                  </div>
                  <div className='flex justify-between gap-4 py-2.5'>
                    <dt className='text-ink/65'>Opened</dt>
                    <dd className='font-medium text-ink'>
                      {formatDate(account.createdAt)}
                    </dd>
                  </div>
                </dl>
              </section>

              <section
                aria-labelledby='manage-heading'
                className='rounded-3xl border border-line bg-surface p-5'
              >
                <h2
                  id='manage-heading'
                  className='text-base font-semibold text-ink'
                >
                  Manage account
                </h2>
                <p className='mt-1 text-sm text-ink/70'>
                  {canMove
                    ? 'Freeze the account if you think someone else is using it. You can unfreeze it at any time.'
                    : `Money movement is unavailable while this account is ${account.status.toLowerCase()}.`}
                </p>
                {actionError && <Alert className='mt-4'>{actionError}</Alert>}
                <div className='mt-4 flex flex-wrap gap-3'>
                  {account.status === 'ACTIVE' && (
                    <Button
                      variant='outline'
                      size='sm'
                      isLoading={pendingAction === 'freeze'}
                      onClick={() => runStatusChange('freeze')}
                    >
                      Freeze account
                    </Button>
                  )}
                  {account.status === 'FROZEN' && (
                    <Button
                      variant='primary'
                      size='sm'
                      isLoading={pendingAction === 'unfreeze'}
                      onClick={() => runStatusChange('unfreeze')}
                    >
                      Unfreeze account
                    </Button>
                  )}
                  {canClose && !confirmClose && (
                    <Button
                      variant='outline'
                      size='sm'
                      onClick={() => setConfirmClose(true)}
                    >
                      Close account
                    </Button>
                  )}
                </div>
                {canClose && confirmClose && (
                  <div
                    className='mt-4 rounded-2xl border border-red-200 bg-red-50 p-4'
                    role='alertdialog'
                    aria-labelledby='close-heading'
                  >
                    <p
                      id='close-heading'
                      className='text-sm font-medium text-red-900'
                    >
                      Close {name}?
                    </p>
                    <p className='mt-1 text-sm text-red-800'>
                      Closing is permanent. You won&apos;t be able to use this
                      account number again.
                    </p>
                    <div className='mt-3 flex gap-3'>
                      <Button
                        variant='primary'
                        size='sm'
                        className='bg-red-700 hover:bg-red-800'
                        isLoading={pendingAction === 'close'}
                        onClick={() => runStatusChange('close')}
                      >
                        Confirm close
                      </Button>
                      <Button
                        variant='outline'
                        size='sm'
                        onClick={() => setConfirmClose(false)}
                      >
                        Keep account
                      </Button>
                    </div>
                  </div>
                )}
                {canClose && !confirmClose && (
                  <p className='mt-3 text-sm text-ink/65'>
                    Closing is available because the balance is{' '}
                    {formatMoney(0, account.currency)}.
                  </p>
                )}
              </section>
            </div>
          </div>

          <div className='mt-6 space-y-6'>
            <PeriodStatements
              key={`period-${account.id}`}
              accountId={account.id}
            />
            <StatementJobs key={account.id} accountId={account.id} />
          </div>
        </div>
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
};

export default AccountDetailsPage;
