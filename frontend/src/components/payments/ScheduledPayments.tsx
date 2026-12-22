'use client';

import { useState } from 'react';
import { CalendarClock } from 'lucide-react';
import Button from '@/components/ui/Button';
import { Alert, LoadingPanel } from '@/components/ui/Feedback';
import {
  frequencyLabels,
  PayeesAPI,
  type ScheduledPayment,
} from '@/lib/api/payees';
import { formatCalendarDate, formatMoney } from '@/lib/format';

const outcomes = {
  PAID: 'Paid',
  UNDER_REVIEW: 'Under review',
  FAILED: 'Not paid',
};

function LastRun({ payment }: { payment: ScheduledPayment }) {
  const run = payment.lastRun;
  if (!run) return null;
  const failed = run.outcome === 'FAILED';
  return (
    <p className={`mt-1 text-xs ${failed ? 'text-red-700' : 'text-ink/65'}`}>
      {outcomes[run.outcome]} on {formatCalendarDate(run.date)}
      {failed && run.failureDetail && `: ${run.failureDetail}`}
    </p>
  );
}

/** Payments set up in advance: the coming ones, which can be cancelled, and the ones that ended. */
export default function ScheduledPayments({
  payments,
  error,
  onChanged,
}: {
  payments?: ScheduledPayment[];
  error?: string;
  onChanged: () => void;
}) {
  const [cancelling, setCancelling] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [cancelError, setCancelError] = useState('');

  async function cancel(id: string) {
    setCancelError('');
    setBusy(true);
    try {
      await PayeesAPI.cancelScheduled(id);
      setCancelling(undefined);
      onChanged();
    } catch (failure) {
      setCancelError((failure as Error).message);
    } finally {
      setBusy(false);
    }
  }

  const active = payments?.filter(payment => payment.status === 'ACTIVE') ?? [];
  const ended = payments?.filter(payment => payment.status !== 'ACTIVE') ?? [];

  return (
    <section
      aria-labelledby='scheduled-payments-heading'
      className='min-w-0 rounded-3xl border border-line bg-surface p-5'
    >
      <h2
        id='scheduled-payments-heading'
        className='mb-3 text-base font-semibold text-ink'
      >
        Scheduled payments
      </h2>
      {cancelError && <Alert className='mb-3'>{cancelError}</Alert>}
      {error ? (
        <Alert>{error}</Alert>
      ) : !payments ? (
        <LoadingPanel label='Loading scheduled payments' rows={2} />
      ) : active.length === 0 ? (
        <p className='py-3 text-sm text-ink/70'>
          Nothing coming up. To schedule a payment, choose a payee and then
          “Later, or repeat it”.
        </p>
      ) : (
        <ul className='divide-y divide-line'>
          {active.map(payment => (
            <li key={payment.id} className='py-3'>
              <div className='flex items-start gap-3'>
                <CalendarClock
                  className='mt-0.5 h-5 w-5 shrink-0 text-brass'
                  aria-hidden='true'
                />
                <div className='min-w-0 flex-1 text-sm'>
                  <p className='truncate font-semibold text-ink'>
                    {payment.payeeName}
                  </p>
                  <p className='text-ink/70'>
                    {payment.nextDate && formatCalendarDate(payment.nextDate)}
                    {' · '}
                    {frequencyLabels[payment.frequency]}
                    {payment.endDate &&
                      ` until ${formatCalendarDate(payment.endDate)}`}
                  </p>
                  <LastRun payment={payment} />
                </div>
                <div className='text-right text-sm'>
                  <p className='money font-semibold text-ink'>
                    {formatMoney(Number(payment.amount))}
                  </p>
                  <button
                    type='button'
                    aria-label={`Cancel payment to ${payment.payeeName}`}
                    onClick={() => {
                      setCancelError('');
                      setCancelling(payment.id);
                    }}
                    className='mt-1 rounded text-xs font-medium text-brass hover:text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
                  >
                    Cancel
                  </button>
                </div>
              </div>
              {cancelling === payment.id && (
                <div className='mt-2 flex flex-wrap items-center gap-3 rounded-2xl bg-red-50 px-4 py-3 text-sm text-red-900'>
                  <span className='flex-1'>
                    {payment.frequency === 'ONCE'
                      ? 'Cancel this payment?'
                      : 'Cancel this and all later payments?'}
                  </span>
                  <Button
                    size='sm'
                    isLoading={busy}
                    className='bg-red-700 hover:bg-red-800'
                    onClick={() => cancel(payment.id)}
                  >
                    Yes, cancel
                  </Button>
                  <Button
                    size='sm'
                    variant='outline'
                    onClick={() => setCancelling(undefined)}
                  >
                    Keep
                  </Button>
                </div>
              )}
            </li>
          ))}
        </ul>
      )}
      {ended.length > 0 && (
        <details className='mt-2 text-sm'>
          <summary className='cursor-pointer font-medium text-brass hover:text-ink'>
            Finished and cancelled ({ended.length})
          </summary>
          <ul className='divide-y divide-line'>
            {ended.map(payment => (
              <li key={payment.id} className='flex justify-between gap-4 py-2'>
                <div className='min-w-0'>
                  <p className='truncate text-ink'>{payment.payeeName}</p>
                  {payment.status === 'CANCELLED' && (
                    <p className='mt-1 text-xs text-ink/65'>Cancelled</p>
                  )}
                  <LastRun payment={payment} />
                </div>
                <p className='money text-ink'>
                  {formatMoney(Number(payment.amount))}
                </p>
              </li>
            ))}
          </ul>
        </details>
      )}
    </section>
  );
}
