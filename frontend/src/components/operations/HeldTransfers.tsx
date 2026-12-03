'use client';

import { FormEvent, useState } from 'react';
import Button from '@/components/ui/Button';
import StatusPill from '@/components/ui/StatusPill';
import AiReviewPanel from '@/components/operations/AiReviewPanel';
import {
  agentApi,
  type HeldAiReview,
  type HeldReviewContext,
} from '@/lib/api/agent';

type Decision = 'release' | 'reject';

export default function HeldTransfers() {
  const [input, setInput] = useState('');
  const [id, setId] = useState<number>();
  const [context, setContext] = useState<HeldReviewContext>();
  const [review, setReview] = useState<HeldAiReview | null>();
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [pending, setPending] = useState<Decision>();
  const [busy, setBusy] = useState(false);

  async function load(event?: FormEvent) {
    event?.preventDefault();
    const value = Number(input.trim());
    if (!Number.isSafeInteger(value) || value <= 0) {
      setError('Enter a transaction ID (a positive whole number).');
      return;
    }
    setError('');
    setNotice('');
    setPending(undefined);
    setContext(undefined);
    setReview(undefined);
    setId(value);
    try {
      setContext(await agentApi.heldContext(value));
    } catch (failure) {
      setId(undefined);
      setError(
        failure instanceof Error ? failure.message : 'Could not load transfer.',
      );
      return;
    }
    try {
      setReview(await agentApi.heldAiReview(value));
    } catch {
      setReview(null);
    }
  }

  async function decide(decision: Decision) {
    if (!id || busy) return;
    setBusy(true);
    setError('');
    try {
      await (
        decision === 'release' ? agentApi.releaseHeld : agentApi.rejectHeld
      )(id);
      setNotice(
        decision === 'release' ? 'Transfer released.' : 'Transfer rejected.',
      );
      setPending(undefined);
      setContext(await agentApi.heldContext(id));
    } catch (failure) {
      setError(
        failure instanceof Error ? failure.message : 'The decision failed.',
      );
    } finally {
      setBusy(false);
    }
  }

  const transaction = context?.transaction;
  const stats = context?.customerStats;
  const held = transaction?.status === 'HELD';

  return (
    <div className='mx-auto max-w-3xl space-y-5'>
      <form onSubmit={load} className='flex flex-wrap items-end gap-3'>
        <label className='text-sm font-medium text-ink'>
          Held transaction ID
          <input
            className='mt-1 block rounded-xl border border-line bg-surface p-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
            inputMode='numeric'
            value={input}
            onChange={event => setInput(event.target.value)}
          />
        </label>
        <Button type='submit'>Load transfer</Button>
      </form>
      {error && (
        <p role='alert' className='text-sm text-red-700'>
          {error}
        </p>
      )}
      {notice && (
        <p role='status' className='text-sm text-ink'>
          {notice}
        </p>
      )}
      {transaction && stats && (
        <article className='space-y-4 rounded-3xl border border-line bg-surface p-5'>
          <div className='flex flex-wrap items-center justify-between gap-2'>
            <h2 className='text-lg font-semibold text-ink'>
              Transaction #{transaction.id}
            </h2>
            {transaction.status && <StatusPill status={transaction.status} />}
          </div>
          <p className='text-sm text-ink'>
            {transaction.type} · {transaction.amount} · from account{' '}
            {transaction.fromAccountId ?? '—'} to account{' '}
            {transaction.toAccountId ?? '—'} · customer {transaction.userId}
          </p>
          <ul className='grid gap-1 text-sm text-ink/80 sm:grid-cols-2'>
            <li>
              Last {stats.lookbackDays} days: {stats.completedCount} completed,{' '}
              {stats.completedTotal} total
            </li>
            <li>
              Median {stats.medianAmount ?? 'n/a'} · max{' '}
              {stats.maxAmount ?? 'n/a'}
            </li>
            <li>
              Last 24h: {stats.last24hCount} transfers, {stats.last24hTotal}
            </li>
            <li>
              Prior holds {stats.heldCount} · cancelled {stats.cancelledCount}
            </li>
            <li>Prior transfers to this payee {stats.payeePriorTransfers}</li>
          </ul>
          <AiReviewPanel review={review} />
          {held && !pending && (
            <div className='flex gap-2'>
              <Button onClick={() => setPending('release')}>Release</Button>
              <Button variant='outline' onClick={() => setPending('reject')}>
                Reject
              </Button>
            </div>
          )}
          {held && pending && (
            <div
              role='alertdialog'
              aria-label='Confirm decision'
              className='space-y-2 rounded-xl border border-line bg-[#f6f1e6] p-3'
            >
              <p className='text-sm'>
                {pending === 'release'
                  ? 'Release this transfer to the payee?'
                  : 'Reject this transfer and return the funds?'}
              </p>
              <div className='flex gap-2'>
                <Button disabled={busy} onClick={() => void decide(pending)}>
                  {pending === 'release' ? 'Confirm release' : 'Confirm reject'}
                </Button>
                <Button
                  variant='outline'
                  disabled={busy}
                  onClick={() => setPending(undefined)}
                >
                  Cancel
                </Button>
              </div>
            </div>
          )}
          {!held && (
            <p className='text-sm text-ink/70'>
              This transfer is no longer held.
            </p>
          )}
        </article>
      )}
    </div>
  );
}
