'use client';

import React, { useEffect, useRef, useState } from 'react';
import Link from 'next/link';
import { useParams } from 'next/navigation';
import { ArrowLeft } from 'lucide-react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import Button from '@/components/ui/Button';
import { Alert, Skeleton } from '@/components/ui/Feedback';
import MovementStatus from '@/components/accounts/MovementStatus';
import { AccountsAPI, Account } from '@/lib/api/accounts';
import { useMovement } from '@/lib/api/movements';
import { isValidAmount } from '@/lib/api/fx-transfer';
import {
  accountName,
  availableFunds,
  formatMoney,
  maskAccount,
} from '@/lib/format';
import {
  AmountInput,
  fieldClass,
  MovementSteps,
  ReviewDetails,
  SecurityNote,
} from './MovementFlow';

type Kind = 'DEPOSIT' | 'WITHDRAWAL';

const copy: Record<
  Kind,
  {
    title: string;
    noun: string;
    verb: string;
    side: string;
    placeholder: string;
  }
> = {
  DEPOSIT: {
    title: 'Make a deposit',
    noun: 'deposit',
    verb: 'Deposit',
    side: 'To',
    placeholder: 'e.g. Cash deposit',
  },
  WITHDRAWAL: {
    title: 'Withdraw funds',
    noun: 'withdrawal',
    verb: 'Withdraw',
    side: 'From',
    placeholder: 'e.g. ATM withdrawal',
  },
};

function accountLabel(account: Account) {
  return `${accountName(account)} ${maskAccount(account.accountNumber)}`;
}

/**
 * Deposit and withdrawal share one flow: enter the amount, review it, confirm. The movement is
 * only sent from the review step, and the saved submission (see useMovement) makes a reload or
 * retry replay the same request instead of moving the money twice.
 */
export default function SingleAccountMovement({ kind }: { kind: Kind }) {
  const params = useParams();
  const accountId = params.id as string;
  const text = copy[kind];
  const [account, setAccount] = useState<Account | null>(null);
  const [amount, setAmount] = useState('');
  const [description, setDescription] = useState('');
  const [isLoading, setIsLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [reviewing, setReviewing] = useState(false);
  const [amountInvalid, setAmountInvalid] = useState(false);

  const movement = useMovement(kind, accountId);
  const submitted = movement.submission;

  useEffect(() => {
    const fetchAccountDetails = async () => {
      try {
        setIsLoading(true);
        setLoadError(null);
        const response = await AccountsAPI.getAccount(parseInt(accountId, 10));
        if (response.success && response.data) {
          setAccount(response.data);
        } else {
          setLoadError(response.message || 'Failed to load account details');
        }
      } catch {
        setLoadError('Failed to load account details');
      } finally {
        setIsLoading(false);
      }
    };

    if (accountId) {
      fetchAccountDetails();
    }
  }, [accountId]);

  // Once the movement posts, reload the account so the balance and limits on screen are current.
  const outcomeStatus = submitted?.outcome?.status;
  useEffect(() => {
    if (outcomeStatus !== 'POSTED' || !accountId) return;
    let active = true;
    void AccountsAPI.getAccount(parseInt(accountId, 10)).then(response => {
      if (active && response.success && response.data)
        setAccount(response.data);
    });
    return () => {
      active = false;
    };
  }, [outcomeStatus, accountId]);

  const step = submitted ? 'done' : reviewing ? 'review' : 'details';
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
    setAmount('');
    setDescription('');
  };

  const movementLocked = account != null && account.status !== 'ACTIVE';
  const available = account ? availableFunds(account) : 0;

  const review = (event: React.FormEvent) => {
    event.preventDefault();
    if (!account) return;
    if (movementLocked) {
      setError(
        `This account is ${account.status.toLowerCase()} and cannot move money.`,
      );
      return;
    }
    if (!isValidAmount(amount, account.currency)) {
      setAmountInvalid(true);
      setError('Please enter a valid amount');
      return;
    }
    if (kind === 'WITHDRAWAL' && Number(amount) > available) {
      setAmountInvalid(true);
      setError(
        `That's more than the ${formatMoney(available, account.currency)} available in this account.`,
      );
      return;
    }
    setError(null);
    setAmountInvalid(false);
    setReviewing(true);
  };

  const confirm = () => {
    if (!account) return;
    movement.submit({
      type: kind,
      ...(kind === 'DEPOSIT'
        ? { toAccountId: Number(accountId) }
        : { fromAccountId: Number(accountId) }),
      money: { currency: account.currency, amount },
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
            <Skeleton className='h-72 w-full rounded-3xl' />
          </div>
        </AuthenticatedLayout>
      </ProtectedRoute>
    );
  }

  if (!account) {
    return (
      <ProtectedRoute requireAuth={true}>
        <AuthenticatedLayout>
          <div className='mx-auto max-w-lg py-16 text-center'>
            <h1 className='text-lg font-medium text-ink'>Account not found</h1>
            <p className='mt-2 text-ink/70'>
              {loadError ? `${loadError}. ` : ''}The account you&apos;re looking
              for doesn&apos;t exist or you don&apos;t have permission to view
              it.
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

  return (
    <ProtectedRoute requireAuth={true}>
      <AuthenticatedLayout>
        <div className='mx-auto max-w-xl'>
          <Link
            href={`/accounts/${accountId}`}
            className='mb-4 inline-flex items-center gap-1.5 text-sm font-medium text-ink/70 hover:text-ink'
          >
            <ArrowLeft className='h-4 w-4' aria-hidden='true' />
            Back to account
          </Link>
          <h1 className='mb-1 text-2xl font-semibold tracking-tight text-ink sm:text-3xl'>
            {text.title}
          </h1>
          <p className='mb-6 text-sm text-ink/70'>
            {text.side} {accountLabel(account)} ·{' '}
            {formatMoney(available, account.currency)} available
          </p>

          <MovementSteps current={step} />

          <div ref={stepRef} tabIndex={-1} className='focus:outline-none'>
            {step === 'done' ? (
              <MovementStatus
                movement={movement}
                doneHref={`/accounts/${accountId}`}
                onStartNew={startAgain}
                details={[[text.side, accountLabel(account)]]}
              />
            ) : step === 'review' ? (
              <section
                aria-labelledby='review-heading'
                className='rounded-3xl border border-line bg-surface p-6'
              >
                <MovementStatus movement={movement} />
                <h2
                  id='review-heading'
                  className='text-lg font-semibold text-ink'
                >
                  Check your {text.noun}
                </h2>
                <div className='mt-4'>
                  <ReviewDetails
                    rows={[
                      [text.side, accountLabel(account)],
                      [
                        'Amount',
                        <span key='amount' className='money text-base'>
                          {formatMoney(Number(amount), account.currency)}
                        </span>,
                      ],
                      ['Description', description.trim() || 'None'],
                      ['When', 'Now'],
                      [
                        'Available after',
                        <span key='after' className='money'>
                          {formatMoney(
                            kind === 'DEPOSIT'
                              ? available + Number(amount)
                              : available - Number(amount),
                            account.currency,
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
                    Confirm {text.noun}
                  </Button>
                </div>
              </section>
            ) : (
              <form
                onSubmit={review}
                noValidate
                className='space-y-5 rounded-3xl border border-line bg-surface p-6'
              >
                <MovementStatus movement={movement} />
                {movementLocked && (
                  <Alert tone='info'>
                    This account is {account.status.toLowerCase()} and cannot
                    accept a {text.noun}.
                  </Alert>
                )}
                {error && <Alert>{error}</Alert>}

                <AmountInput
                  id='amount'
                  currency={account.currency}
                  min='0.01'
                  value={amount}
                  onChange={event => setAmount(event.target.value)}
                  placeholder='0.00'
                  required
                  error={amountInvalid ? error : null}
                  helperText={
                    kind === 'WITHDRAWAL'
                      ? `Up to ${formatMoney(available, account.currency)} available`
                      : undefined
                  }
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
                    onChange={event => setDescription(event.target.value)}
                    placeholder={text.placeholder}
                    className={fieldClass}
                  />
                </div>

                <div className='flex flex-col-reverse gap-3 pt-2 sm:flex-row sm:justify-end'>
                  <Link
                    href={`/accounts/${accountId}`}
                    className='inline-flex items-center justify-center rounded-full border border-line px-4 py-2 text-base font-medium text-ink hover:bg-[#f6f1e6]'
                  >
                    Cancel
                  </Link>
                  <Button type='submit' disabled={movementLocked}>
                    Review {text.noun}
                  </Button>
                </div>
                <SecurityNote>
                  You&apos;ll see a summary before anything moves. Each{' '}
                  {text.noun} is sent once, even if you reload the page.
                </SecurityNote>
              </form>
            )}
          </div>
        </div>
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}
