'use client';

import React, { useState, useEffect, useRef } from 'react';
import { useParams, useSearchParams } from 'next/navigation';
import Link from 'next/link';
import { ArrowDown, ArrowLeft } from 'lucide-react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import Button from '@/components/ui/Button';
import { Alert, Skeleton } from '@/components/ui/Feedback';
import { AccountIcon } from '@/components/accounts/AccountRow';
import { useMovement } from '@/lib/api/movements';
import MovementStatus from '@/components/accounts/MovementStatus';
import FxTransferPanel from '@/components/accounts/FxTransferPanel';
import {
  AmountInput,
  fieldClass,
  MovementSteps,
  ReviewDetails,
  SecurityNote,
} from '@/components/accounts/MovementFlow';
import { AccountsAPI, Account } from '@/lib/api/accounts';
import { isValidAmount } from '@/lib/api/fx-transfer';
import {
  accountName,
  availableFunds,
  formatMoney,
  isCreditCard,
  maskAccount,
} from '@/lib/format';

const cardNotice =
  'A credit card is for purchases. You can transfer money to it, but not out of it.';

function accountLabel(account: Account) {
  return `${accountName(account)} ${maskAccount(account.accountNumber)}`;
}

const TransferPage: React.FC = () => {
  const params = useParams();
  const [fromAccount, setFromAccount] = useState<Account | null>(null);
  // A link can fill these in, for example to repay a credit card.
  const prefill = useSearchParams();
  const [toAccountId, setToAccountId] = useState(prefill?.get('to') ?? '');
  const [amount, setAmount] = useState(prefill?.get('amount') ?? '');
  const [description, setDescription] = useState('');
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [availableAccounts, setAvailableAccounts] = useState<Account[]>([]);
  const [fxSettled, setFxSettled] = useState(false);
  const [reviewing, setReviewing] = useState(false);
  const [amountInvalid, setAmountInvalid] = useState(false);

  const fromAccountId = params.id as string;
  const movement = useMovement('TRANSFER', fromAccountId);
  const submitted = movement.submission;

  useEffect(() => {
    const fetchAccountDetails = async () => {
      try {
        setIsLoading(true);
        setError(null);
        const id = parseInt(fromAccountId, 10);
        const [fromRes, listRes] = await Promise.all([
          AccountsAPI.getAccount(id),
          AccountsAPI.getAccounts(),
        ]);

        if (fromRes.success && fromRes.data) {
          setFromAccount(fromRes.data);
        } else {
          setError(fromRes.message || 'Failed to load account details');
          return;
        }

        if (listRes.success && listRes.data) {
          // Only open accounts can receive money; the source account is not a destination.
          const destinations = listRes.data.filter(
            a => a.id !== id && a.status !== 'CLOSED',
          );
          setAvailableAccounts(destinations);
        }
      } catch {
        setError('Failed to load account details');
      } finally {
        setIsLoading(false);
      }
    };

    if (fromAccountId) {
      fetchAccountDetails();
    }
  }, [fromAccountId]);

  // Once the transfer posts, reload both sides so balances and limits on screen are current.
  const outcomeStatus = submitted?.outcome?.status;
  useEffect(() => {
    if (outcomeStatus !== 'POSTED' || !fromAccountId) return;
    let active = true;
    const id = parseInt(fromAccountId, 10);
    void Promise.all([
      AccountsAPI.getAccount(id),
      AccountsAPI.getAccounts(),
    ]).then(([fromRes, listRes]) => {
      if (!active) return;
      if (fromRes.success && fromRes.data) setFromAccount(fromRes.data);
      if (listRes.success && listRes.data) {
        setAvailableAccounts(
          listRes.data.filter(a => a.id !== id && a.status !== 'CLOSED'),
        );
      }
    });
    return () => {
      active = false;
    };
  }, [outcomeStatus, fromAccountId]);

  const step =
    submitted || fxSettled ? 'done' : reviewing ? 'review' : 'details';
  // Move focus to each new step, since the button that was pressed is gone.
  const stepRef = useRef<HTMLDivElement>(null);
  const firstStep = useRef(true);
  useEffect(() => {
    if (firstStep.current) {
      firstStep.current = false;
      return;
    }
    stepRef.current?.focus();
  }, [step]);

  const startAgain = () => {
    movement.startNew();
    setReviewing(false);
    setToAccountId('');
    setAmount('');
    setDescription('');
  };

  const movementLocked =
    fromAccount != null &&
    (fromAccount.status !== 'ACTIVE' || isCreditCard(fromAccount));
  const toAccount = availableAccounts.find(
    account => String(account.id) === toAccountId,
  );
  // Accounts in different currencies settle at a quoted rate instead of through the same-currency movement.
  const crossCurrency =
    fromAccount != null &&
    toAccount != null &&
    fromAccount.currency !== toAccount.currency;
  const inputsLocked = fxSettled;
  const available = fromAccount ? availableFunds(fromAccount) : 0;

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();

    if (movementLocked) {
      setError(
        fromAccount && isCreditCard(fromAccount)
          ? cardNotice
          : `This account is ${fromAccount?.status.toLowerCase()} and cannot move money.`,
      );
      return;
    }
    if (!fromAccount) return;
    if (!isValidAmount(amount, fromAccount.currency)) {
      setAmountInvalid(true);
      setError('Please enter a valid amount');
      return;
    }
    if (!toAccountId || toAccountId === fromAccountId) {
      setError('Choose a different destination account.');
      return;
    }
    if (Number(amount) > available) {
      setAmountInvalid(true);
      setError(
        `That's more than the ${formatMoney(available, fromAccount.currency)} available in this account.`,
      );
      return;
    }
    if (crossCurrency) {
      setError(
        'These accounts hold different currencies. Get a quote below and confirm it.',
      );
      return;
    }
    setError(null);
    setAmountInvalid(false);
    setReviewing(true);
  };

  const confirm = () => {
    if (!fromAccount) return;
    movement.submit({
      type: 'TRANSFER',
      fromAccountId: Number(fromAccountId),
      toAccountId: Number(toAccountId),
      money: { currency: fromAccount.currency, amount },
      description: description.trim() || undefined,
    });
  };

  if (isLoading) {
    return (
      <ProtectedRoute requireAuth={true}>
        <AuthenticatedLayout>
          <div
            className='mx-auto max-w-xl space-y-4'
            role='status'
            aria-live='polite'
          >
            <span className='sr-only'>Loading account details...</span>
            <Skeleton className='h-8 w-48' />
            <Skeleton className='h-80 w-full rounded-3xl' />
          </div>
        </AuthenticatedLayout>
      </ProtectedRoute>
    );
  }

  if (!fromAccount) {
    return (
      <ProtectedRoute requireAuth={true}>
        <AuthenticatedLayout>
          <div className='mx-auto max-w-lg py-16 text-center'>
            <h1 className='text-lg font-medium text-ink'>Account not found</h1>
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

  const submittedTo = submitted
    ? availableAccounts.find(
        account => account.id === submitted.intent.toAccountId,
      )
    : undefined;

  return (
    <ProtectedRoute requireAuth={true}>
      <AuthenticatedLayout>
        <div className='mx-auto max-w-xl'>
          <Link
            href={`/accounts/${fromAccountId}`}
            className='mb-4 inline-flex items-center gap-1.5 text-sm font-medium text-ink/70 hover:text-ink'
          >
            <ArrowLeft className='h-4 w-4' aria-hidden='true' />
            Back to account
          </Link>
          <h1 className='mb-1 text-2xl font-semibold tracking-tight text-ink sm:text-3xl'>
            Transfer money
          </h1>
          <p className='mb-6 text-sm text-ink/70'>
            Move money between your own Apex accounts.
          </p>

          <MovementSteps current={step} />

          <div ref={stepRef} tabIndex={-1} className='focus:outline-none'>
            {submitted ? (
              <MovementStatus
                movement={movement}
                doneHref={`/accounts/${fromAccountId}`}
                onStartNew={startAgain}
                details={[
                  ['From', accountLabel(fromAccount)],
                  [
                    'To',
                    submittedTo
                      ? accountLabel(submittedTo)
                      : `Account ${submitted.intent.toAccountId}`,
                  ],
                ]}
              />
            ) : step === 'review' && toAccount ? (
              <section
                aria-labelledby='review-heading'
                className='rounded-3xl border border-line bg-surface p-6'
              >
                <MovementStatus movement={movement} />
                <h2
                  id='review-heading'
                  className='text-lg font-semibold text-ink'
                >
                  Check your transfer
                </h2>
                <p className='money mt-4 text-center text-4xl font-semibold tracking-tight text-ink'>
                  {formatMoney(Number(amount), fromAccount.currency)}
                </p>
                <div className='mt-4'>
                  <ReviewDetails
                    rows={[
                      ['From', accountLabel(fromAccount)],
                      ['To', accountLabel(toAccount)],
                      ['Description', description.trim() || 'None'],
                      ['When', 'Now'],
                      [
                        'Available after',
                        <span key='after' className='money'>
                          {formatMoney(
                            available - Number(amount),
                            fromAccount.currency,
                          )}
                        </span>,
                      ],
                    ]}
                  />
                </div>
                <div className='mt-6 flex flex-col-reverse gap-3 sm:flex-row sm:justify-end'>
                  <Button
                    variant='outline'
                    type='button'
                    onClick={() => setReviewing(false)}
                  >
                    Edit
                  </Button>
                  <Button
                    type='button'
                    onClick={confirm}
                    disabled={!movement.ready}
                  >
                    Confirm transfer
                  </Button>
                </div>
              </section>
            ) : (
              <form
                onSubmit={handleSubmit}
                noValidate
                className='space-y-5 rounded-3xl border border-line bg-surface p-6'
              >
                <MovementStatus movement={movement} />
                {movementLocked && (
                  <Alert tone='info'>
                    {isCreditCard(fromAccount)
                      ? cardNotice
                      : `This account is ${fromAccount.status.toLowerCase()} and cannot send a transfer.`}
                  </Alert>
                )}
                {error && <Alert>{error}</Alert>}

                <div>
                  <p className='mb-1.5 text-sm font-medium text-ink'>From</p>
                  <div className='flex items-center gap-3 rounded-2xl bg-[#f6f1e6] px-4 py-3'>
                    <AccountIcon
                      accountType={fromAccount.accountType}
                      className='bg-surface'
                    />
                    <div className='min-w-0 flex-1'>
                      <p className='truncate text-sm font-semibold text-ink'>
                        {accountLabel(fromAccount)}
                      </p>
                      <p className='text-xs text-ink/65'>
                        {formatMoney(available, fromAccount.currency)} available
                      </p>
                    </div>
                  </div>
                </div>

                <div className='flex justify-center' aria-hidden='true'>
                  <span className='flex h-8 w-8 items-center justify-center rounded-full border border-line bg-surface text-ink/65'>
                    <ArrowDown className='h-4 w-4' />
                  </span>
                </div>

                <div>
                  <label
                    htmlFor='toAccount'
                    className='mb-1.5 block text-sm font-medium text-ink'
                  >
                    To account
                  </label>
                  <select
                    id='toAccount'
                    value={toAccountId}
                    disabled={inputsLocked}
                    onChange={e => setToAccountId(e.target.value)}
                    required
                    className={fieldClass}
                  >
                    <option value=''>Choose an account</option>
                    {availableAccounts.map(account => (
                      <option key={account.id} value={account.id}>
                        {accountLabel(account)} ·{' '}
                        {formatMoney(availableFunds(account), account.currency)}{' '}
                        available
                      </option>
                    ))}
                  </select>
                  {availableAccounts.length === 0 && (
                    <p className='mt-1.5 text-sm text-ink/65'>
                      You need a second open account to transfer between.{' '}
                      <Link
                        href='/accounts/new'
                        className='font-medium text-brass underline'
                      >
                        Open an account
                      </Link>
                    </p>
                  )}
                </div>

                <AmountInput
                  id='amount'
                  currency={fromAccount.currency}
                  min='0.01'
                  value={amount}
                  disabled={inputsLocked}
                  onChange={e => setAmount(e.target.value)}
                  placeholder='0.00'
                  required
                  error={amountInvalid ? error : null}
                  helperText={`Up to ${formatMoney(available, fromAccount.currency)} available`}
                />

                <div>
                  <label
                    htmlFor='description'
                    className='mb-1.5 block text-sm font-medium text-ink'
                  >
                    Description{' '}
                    <span className='font-normal text-ink/65'>(optional)</span>
                  </label>
                  <input
                    id='description'
                    type='text'
                    maxLength={140}
                    value={description}
                    disabled={inputsLocked}
                    onChange={e => setDescription(e.target.value)}
                    placeholder='e.g. Savings top-up'
                    className={fieldClass}
                  />
                </div>

                {crossCurrency && toAccount ? (
                  <div className='space-y-4 pt-2'>
                    <FxTransferPanel
                      key={`${fromAccount.id}:${toAccount.id}:${amount}`}
                      from={fromAccount}
                      to={toAccount}
                      amount={amount}
                      description={description}
                      disabled={movementLocked}
                      onSettled={() => setFxSettled(true)}
                    />
                    <div className='flex justify-end'>
                      <Link
                        href={`/accounts/${fromAccountId}`}
                        className='inline-flex items-center justify-center rounded-full border border-line px-4 py-2 text-base font-medium text-ink hover:bg-[#f6f1e6]'
                      >
                        {fxSettled ? 'Back to account' : 'Cancel'}
                      </Link>
                    </div>
                  </div>
                ) : (
                  <div className='flex flex-col-reverse gap-3 pt-2 sm:flex-row sm:justify-end'>
                    <Link
                      href={`/accounts/${fromAccountId}`}
                      className='inline-flex items-center justify-center rounded-full border border-line px-4 py-2 text-base font-medium text-ink hover:bg-[#f6f1e6]'
                    >
                      Cancel
                    </Link>
                    <Button
                      type='submit'
                      disabled={
                        movementLocked || availableAccounts.length === 0
                      }
                    >
                      Review transfer
                    </Button>
                  </div>
                )}
                <SecurityNote>
                  You&apos;ll see a summary before anything moves. Each transfer
                  is sent once, even if you reload the page.
                </SecurityNote>
              </form>
            )}
          </div>
        </div>
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
};

export default TransferPage;
