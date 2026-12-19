'use client';

import React from 'react';
import Link from 'next/link';
import { CircleCheck, CircleX, Clock3, LoaderCircle } from 'lucide-react';
import Button from '@/components/ui/Button';
import TraceLink from '@/components/ui/TraceLink';
import { Alert } from '@/components/ui/Feedback';
import type { useMovement } from '@/lib/api/movements';
import { formatDateTime, formatMoney } from '@/lib/format';
import { ReviewDetails } from './MovementFlow';

// Pending reason codes from the movements API, described as the stage the saga is waiting in.
const pendingStages: Record<string, string> = {
  SCREENING_UNAVAILABLE: 'Waiting for fraud screening',
  LEDGER_UNRESOLVED: 'Waiting for the ledger to confirm the posting',
  LIMIT_BUSY: 'Waiting for the limit check',
};

const nouns: Record<string, string> = {
  DEPOSIT: 'Deposit',
  WITHDRAWAL: 'Withdrawal',
  TRANSFER: 'Transfer',
};

function humanize(code: string) {
  return code.toLowerCase().replaceAll('_', ' ');
}

interface MovementStatusProps {
  movement: ReturnType<typeof useMovement>;
  /** Rows describing what moved (for example From and To), shown on the receipt. */
  details?: Array<[label: string, value: React.ReactNode]>;
  /** Where "Done" takes the customer, usually back to the account. */
  doneHref?: string;
  /** Clears the finished movement and resets the page's form, for "Make another". */
  onStartNew?: () => void;
}

/**
 * The receipt for a deposit, withdrawal or transfer: what happened, the reference to quote, and
 * while the posting is still settling, the stage it is waiting in. The region is live so the
 * outcome is announced when it arrives.
 */
export default function MovementStatus({
  movement,
  details = [],
  doneHref,
  onStartNew,
}: MovementStatusProps) {
  const submission = movement.submission;
  const outcome = submission?.outcome;
  const status = outcome?.status;
  const noun = nouns[submission?.intent.type ?? ''] ?? 'Movement';
  const stage =
    status === 'PENDING' && outcome?.reasonCode
      ? (pendingStages[outcome.reasonCode] ?? humanize(outcome.reasonCode))
      : undefined;

  const heading =
    status === 'POSTED'
      ? `${noun} complete.`
      : status === 'REJECTED'
        ? `${noun} declined.`
        : status === 'PENDING'
          ? `${noun} accepted and awaiting posting.`
          : `Sending your ${noun.toLowerCase()}…`;
  const Icon =
    status === 'POSTED'
      ? CircleCheck
      : status === 'REJECTED'
        ? CircleX
        : status === 'PENDING'
          ? Clock3
          : LoaderCircle;
  const iconTone =
    status === 'POSTED'
      ? 'bg-emerald-50 text-emerald-700'
      : status === 'REJECTED'
        ? 'bg-red-50 text-red-700'
        : 'bg-amber-50 text-amber-800';

  const rows: Array<[string, React.ReactNode]> = submission
    ? [
        [
          'Amount',
          formatMoney(
            Number(submission.intent.money.amount),
            submission.intent.money.currency,
          ),
        ],
        ...details,
        ...(submission.intent.description
          ? [['Description', submission.intent.description] as [string, string]]
          : []),
        ...(outcome
          ? [
              [
                'Reference',
                <span key='ref' className='break-all font-mono text-xs'>
                  {outcome.id}
                </span>,
              ] as [string, React.ReactNode],
            ]
          : []),
        ...(outcome?.createdAt
          ? [
              ['Submitted', formatDateTime(outcome.createdAt)] as [
                string,
                string,
              ],
            ]
          : []),
        ...(stage ? [['Stage', stage] as [string, string]] : []),
      ]
    : [];

  return (
    <div className='space-y-3' role='status' aria-live='polite'>
      {movement.failure && <Alert>{movement.failure}</Alert>}
      {movement.signedOut && (
        <Link
          href='/login'
          className='inline-block text-sm font-medium text-brass underline hover:text-ink'
        >
          Sign in again
        </Link>
      )}
      {submission && (
        <div className='rounded-3xl border border-line bg-surface p-6 text-ink'>
          <div className='flex flex-col items-center text-center'>
            <span
              className={`flex h-14 w-14 items-center justify-center rounded-full ${iconTone}`}
              aria-hidden='true'
            >
              <Icon
                className={`h-7 w-7 ${status || movement.failure ? '' : 'animate-spin'}`}
                strokeWidth={1.8}
              />
            </span>
            <p className='mt-3 text-lg font-semibold'>{heading}</p>
            {status === 'REJECTED' && outcome?.reasonCode && (
              <p className='mt-1 text-sm text-ink/70'>
                Reason: {humanize(outcome.reasonCode)}
              </p>
            )}
            {status === 'PENDING' && (
              <p className='mt-1 max-w-md text-sm text-ink/70'>
                Settlement is asynchronous: your request is recorded and the
                posting completes in the background. This page checks again
                automatically.
              </p>
            )}
          </div>
          <div className='mt-5'>
            <ReviewDetails rows={rows} />
          </div>
          <TraceLink traceId={submission.traceId} className='mt-3' />
          {status && status !== 'PENDING' && (
            <div className='mt-5 flex flex-wrap justify-center gap-3'>
              {doneHref && (
                <Link
                  href={doneHref}
                  // Leaving clears the finished receipt so the next visit starts a fresh form.
                  onClick={movement.startNew}
                  className='inline-flex items-center justify-center rounded-full bg-ink px-5 py-2 text-sm font-medium text-canvas hover:bg-[#24362f]'
                >
                  Done
                </Link>
              )}
              <Button
                type='button'
                variant='outline'
                size='sm'
                onClick={onStartNew ?? movement.startNew}
              >
                Make another {noun.toLowerCase()}
              </Button>
            </div>
          )}
          {status === 'PENDING' && doneHref && (
            <div className='mt-5 flex justify-center'>
              <Link
                href={doneHref}
                className='inline-flex items-center justify-center rounded-full border border-line px-5 py-2 text-sm font-medium text-ink hover:bg-[#f6f1e6]'
              >
                Back to account
              </Link>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
