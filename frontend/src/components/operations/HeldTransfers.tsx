'use client';

import { FormEvent, useCallback, useEffect, useState } from 'react';
import Button from '@/components/ui/Button';
import StatusPill from '@/components/ui/StatusPill';
import AiReviewPanel from '@/components/operations/AiReviewPanel';
import {
  agentApi,
  type HeldAiReview,
  type HeldReviewContext,
  type HeldTransferListItem,
} from '@/lib/api/agent';

type Decision = 'release' | 'reject';

const riskStyles: Record<string, string> = {
  LOW: 'bg-emerald-50 text-emerald-800',
  MEDIUM: 'bg-amber-50 text-amber-900',
  HIGH: 'bg-red-50 text-red-800',
};

const formatDate = (value?: string) =>
  value ? new Date(value).toLocaleString() : '—';

export default function HeldTransfers() {
  const [input, setInput] = useState('');
  const [id, setId] = useState<number>();
  const [context, setContext] = useState<HeldReviewContext>();
  const [review, setReview] = useState<HeldAiReview | null>();
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [pending, setPending] = useState<Decision>();
  const [busy, setBusy] = useState(false);
  const [items, setItems] = useState<HeldTransferListItem[]>([]);
  const [nextBeforeId, setNextBeforeId] = useState<number | null>(null);
  const [listState, setListState] = useState<'loading' | 'ready' | 'failed'>(
    'loading',
  );

  const loadList = useCallback((beforeId?: number) => {
    setListState('loading');
    return agentApi.heldTransfers(beforeId).then(
      page => {
        setItems(current =>
          beforeId === undefined ? page.items : [...current, ...page.items],
        );
        setNextBeforeId(page.nextBeforeId ?? null);
        setListState('ready');
      },
      () => setListState('failed'),
    );
  }, []);

  useEffect(() => {
    // The initial state is already 'loading'; only the result is applied here.
    let active = true;
    agentApi.heldTransfers().then(
      page => {
        if (!active) return;
        setItems(page.items);
        setNextBeforeId(page.nextBeforeId ?? null);
        setListState('ready');
      },
      () => active && setListState('failed'),
    );
    return () => {
      active = false;
    };
  }, []);

  function lookup(event: FormEvent) {
    event.preventDefault();
    const value = Number(input.trim());
    if (!Number.isSafeInteger(value) || value <= 0) {
      setError('Enter a transaction ID (a positive whole number).');
      return;
    }
    void load(value);
  }

  async function load(value: number) {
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
      void loadList();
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
      <section aria-labelledby='held-list-heading' className='space-y-3'>
        <div className='flex flex-wrap items-center justify-between gap-2'>
          <h2 id='held-list-heading' className='text-lg font-semibold text-ink'>
            Held transfers
          </h2>
          <p className='text-xs font-medium uppercase tracking-wide text-ink/70'>
            AI review is advisory — the decision is yours
          </p>
        </div>
        {listState === 'failed' && (
          <p role='alert' className='text-sm text-red-700'>
            Could not load held transfers.
          </p>
        )}
        {listState === 'ready' && items.length === 0 && (
          <p role='status' className='text-sm text-ink/70'>
            No transfers are waiting for review.
          </p>
        )}
        {items.length > 0 && (
          <ul className='divide-y divide-line rounded-3xl border border-line bg-surface'>
            {items.map(({ transaction: row, aiReview }) => (
              <li key={row.id}>
                <button
                  type='button'
                  aria-label={`Review transfer ${row.id}`}
                  aria-current={row.id === id ? 'true' : undefined}
                  onClick={() => row.id !== undefined && void load(row.id)}
                  className='flex w-full flex-wrap items-center justify-between gap-2 p-4 text-left text-sm text-ink hover:bg-[#f6f1e6] focus:outline-none focus:ring-2 focus:ring-brass'
                >
                  <span>
                    <span className='font-semibold'>#{row.id}</span> ·{' '}
                    {row.amount} · account {row.fromAccountId ?? '—'} to{' '}
                    {row.toAccountId ?? '—'}
                    <span className='block text-xs text-ink/70'>
                      {formatDate(row.timestamp)}
                    </span>
                  </span>
                  {aiReview ? (
                    <span
                      className={`inline-flex rounded-full px-2.5 py-1 text-xs font-medium ${riskStyles[aiReview.riskLevel] ?? 'bg-stone-100 text-stone-700'}`}
                    >
                      {aiReview.riskLevel} risk
                    </span>
                  ) : (
                    <span className='text-xs text-ink/70'>
                      Not reviewed yet
                    </span>
                  )}
                </button>
              </li>
            ))}
          </ul>
        )}
        {listState === 'loading' && (
          <p role='status' className='text-sm text-ink/70'>
            Loading held transfers…
          </p>
        )}
        {nextBeforeId !== null && listState === 'ready' && (
          <Button variant='outline' onClick={() => void loadList(nextBeforeId)}>
            Load more
          </Button>
        )}
      </section>
      <form onSubmit={lookup} className='flex flex-wrap items-end gap-3'>
        <label className='text-sm font-medium text-ink'>
          Held transaction ID
          <input
            className='mt-1 block rounded-xl border border-line bg-surface p-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
            inputMode='numeric'
            value={input}
            onChange={event => setInput(event.target.value)}
          />
        </label>
        <Button type='submit' variant='outline'>
          Load transfer
        </Button>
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
            <h3 className='text-lg font-semibold text-ink'>
              Transaction #{transaction.id}
            </h3>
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
