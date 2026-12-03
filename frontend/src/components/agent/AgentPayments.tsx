'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import Button from '@/components/ui/Button';
import StatusPill from '@/components/ui/StatusPill';
import {
  agentApi,
  humanizeReason,
  isAwaitingConfirmation,
  sortPayments,
  type AgentPayment,
} from '@/lib/api/agent';

const inFlight = new Set(['SUBMITTED', 'CHECKING', 'EXECUTING']);
export const pollIntervalMs = 5000;

/** Loads the caller's agent payments and re-polls every 5 s while something is unsettled. */
export function useAgentPayments() {
  const [payments, setPayments] = useState<AgentPayment[]>();
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const unsettled = useRef(false);

  const refresh = useCallback(() => setRevision(value => value + 1), []);

  useEffect(() => {
    const controller = new AbortController();
    agentApi
      .listPayments(controller.signal)
      .then(result => {
        const sorted = sortPayments(Array.isArray(result) ? result : []);
        unsettled.current = sorted.some(
          item => isAwaitingConfirmation(item) || inFlight.has(item.status),
        );
        setPayments(sorted);
        setError('');
      })
      .catch((failure: unknown) => {
        if (controller.signal.aborted) return;
        setError(
          failure instanceof Error && failure.message
            ? failure.message
            : 'Agent payments could not be loaded.',
        );
      });
    return () => controller.abort();
  }, [revision]);

  useEffect(() => {
    const timer = setInterval(() => {
      if (unsettled.current) setRevision(value => value + 1);
    }, pollIntervalMs);
    return () => clearInterval(timer);
  }, []);

  return { payments, error, refresh };
}

function money(payment: AgentPayment) {
  return `${payment.amount ?? '?'} ${payment.currency ?? ''}`.trim();
}

function describe(payment: AgentPayment) {
  return `${money(payment)} to account ${payment.toAccountId ?? '?'}`;
}

export function PendingApprovalCard({
  payment,
  onDone,
}: {
  payment: AgentPayment;
  onDone: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  async function decide(action: 'confirm' | 'reject') {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      await (action === 'confirm' ? agentApi.confirm : agentApi.reject)(
        payment.workflowId,
      );
      onDone();
    } catch (failure) {
      setError(
        failure instanceof Error
          ? failure.message
          : 'The decision could not be sent.',
      );
      onDone();
    } finally {
      setBusy(false);
    }
  }

  return (
    <li className='space-y-2 rounded-2xl border border-amber-300 bg-amber-50 p-4'>
      <p className='font-medium text-ink'>
        Your AI assistant wants to pay {describe(payment)}
      </p>
      {payment.description && (
        <p className='text-sm text-ink/70'>{payment.description}</p>
      )}
      <p className='text-sm text-ink/70'>
        Nothing moves until you approve. This request expires if you do not
        answer.
      </p>
      {error && (
        <p role='alert' className='text-sm text-red-700'>
          {error}
        </p>
      )}
      <div className='flex gap-2'>
        <Button
          size='sm'
          disabled={busy}
          onClick={() => void decide('confirm')}
        >
          Approve
        </Button>
        <Button
          size='sm'
          variant='outline'
          disabled={busy}
          onClick={() => void decide('reject')}
        >
          Decline
        </Button>
      </div>
    </li>
  );
}

/** Small banner for the AI assistant page: only shows when something awaits the customer. */
export function PendingApprovalsBanner() {
  const { payments, refresh } = useAgentPayments();
  const pending = (payments ?? []).filter(isAwaitingConfirmation);
  if (pending.length === 0) return null;
  return (
    <section
      aria-label='Payments awaiting your approval'
      className='mb-4 space-y-2'
    >
      <h2 className='text-sm font-semibold text-ink'>
        {pending.length === 1
          ? '1 payment needs your approval'
          : `${pending.length} payments need your approval`}
      </h2>
      <ul className='space-y-2'>
        {pending.map(payment => (
          <PendingApprovalCard
            key={payment.workflowId}
            payment={payment}
            onDone={refresh}
          />
        ))}
      </ul>
    </section>
  );
}

export default function AgentPayments() {
  const { payments, error, refresh } = useAgentPayments();
  const pending = (payments ?? []).filter(isAwaitingConfirmation);
  const history = (payments ?? []).filter(
    item => !isAwaitingConfirmation(item),
  );

  return (
    <div className='mx-auto max-w-3xl space-y-6'>
      <section aria-labelledby='agent-pending'>
        <h2 id='agent-pending' className='text-lg font-semibold text-ink'>
          Awaiting your approval
        </h2>
        {error && (
          <p role='alert' className='mt-2 text-red-700'>
            {error}
          </p>
        )}
        {!error && !payments && (
          <p role='status' className='mt-2 text-sm text-ink/70'>
            Loading agent payments…
          </p>
        )}
        {payments && pending.length === 0 && (
          <p className='mt-2 text-sm text-ink/70'>
            Nothing is waiting for you.
          </p>
        )}
        <ul className='mt-3 space-y-3'>
          {pending.map(payment => (
            <PendingApprovalCard
              key={payment.workflowId}
              payment={payment}
              onDone={refresh}
            />
          ))}
        </ul>
      </section>
      <section aria-labelledby='agent-history'>
        <h2 id='agent-history' className='text-lg font-semibold text-ink'>
          History
        </h2>
        {payments && history.length === 0 && (
          <p className='mt-2 text-sm text-ink/70'>No agent payments yet.</p>
        )}
        <ul className='mt-3 space-y-2'>
          {history.map(payment => (
            <li
              key={payment.workflowId}
              className='flex flex-wrap items-center justify-between gap-2 rounded-2xl border border-line bg-surface p-4'
            >
              <div>
                <p className='font-medium text-ink'>{describe(payment)}</p>
                {payment.description && (
                  <p className='text-sm text-ink/70'>{payment.description}</p>
                )}
                {payment.reason && (
                  <p className='text-sm text-ink/70'>
                    {humanizeReason(payment.reason)}
                  </p>
                )}
                {payment.createdAt && (
                  <p className='text-xs text-ink/50'>
                    {new Date(payment.createdAt).toLocaleString()}
                  </p>
                )}
              </div>
              <StatusPill status={payment.status} />
            </li>
          ))}
        </ul>
      </section>
      <Button variant='outline' onClick={refresh}>
        Refresh
      </Button>
    </div>
  );
}
