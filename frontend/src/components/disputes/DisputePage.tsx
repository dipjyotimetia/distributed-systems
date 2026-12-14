'use client';

import { FormEvent, useEffect, useRef, useState } from 'react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import Button from '@/components/ui/Button';
import PendingApproval from '@/components/disputes/PendingApproval';
import { useAuth } from '@/lib/auth/context';
import TraceLink from '@/components/ui/TraceLink';
import { Dispute, DisputeQueue, requestDisputes, requestDisputesTraced, withdrawDispute } from '@/lib/api/disputes';

function DisputeForm({ label, limit, submitLabel, onSubmit }: {
  label: string;
  limit: number;
  submitLabel: string;
  onSubmit: (value: string, key: string) => Promise<void>;
}) {
  const command = useRef<{ text: string; key: string } | null>(null);
  const [value, setValue] = useState('');
  const [sending, setSending] = useState(false);
  const [error, setError] = useState('');

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setError('');
    setSending(true);
    try {
      const text = value.trim();
      if (command.current?.text !== text) command.current = { text, key: crypto.randomUUID() };
      await onSubmit(text, command.current.key);
      command.current = null;
      setValue('');
    } catch (error) {
      setError(error instanceof Error ? error.message : 'Could not save dispute');
    } finally {
      setSending(false);
    }
  }

  return (
    <form className="mt-4 space-y-3" onSubmit={submit}>
      <label className="block text-sm font-medium text-ink">
        {label}
        <textarea
          className="mt-2 block w-full rounded-xl border border-line bg-surface p-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass"
          value={value}
          onChange={event => setValue(event.target.value)}
          maxLength={limit}
          required
          rows={3}
        />
      </label>
      {error && <p role="alert" className="text-sm text-red-700">{error}</p>}
      <Button type="submit" disabled={sending || !value.trim()}>{submitLabel}</Button>
    </form>
  );
}

function Cases({ operations, transferId }: { operations: boolean; transferId?: number }) {
  const [items, setItems] = useState<Dispute[]>([]);
  const [page, setPage] = useState(1);
  const [hasMore, setHasMore] = useState(false);
  const [revision, refresh] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [notice, setNoticeText] = useState('');
  const [noticeTrace, setNoticeTrace] = useState<string>();
  const [filed, setFiled] = useState(false);
  const { user } = useAuth();
  const prefix = operations ? '/api/v1/operations/disputes' : '/api/v1/disputes';

  useEffect(() => {
    const controller = new AbortController();
    async function load() {
      try {
        if (operations) {
          const result = await requestDisputes<DisputeQueue>(`${prefix}?page=${page}`, undefined, controller.signal);
          if (controller.signal.aborted) return;
          setItems(result.items);
          setHasMore(result.hasMore);
        } else {
          const result = await requestDisputes<Dispute[]>(prefix, undefined, controller.signal);
          if (controller.signal.aborted) return;
          setItems(result);
        }
      } catch (error) {
        if (!controller.signal.aborted) {
          setError(error instanceof Error ? error.message : 'Could not load disputes');
        }
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    }
    void load();
    return () => controller.abort();
  }, [operations, page, prefix, revision]);

  function setNotice(message: string, traceId?: string) {
    setNoticeText(message);
    setNoticeTrace(traceId);
  }

  function reload() {
    setLoading(true);
    setError('');
    refresh(current => current + 1);
  }

  return (
    <div className="mx-auto max-w-3xl space-y-5">
      <p className="text-xs font-medium uppercase tracking-[0.18em] text-brass">{operations ? 'Operations' : 'Disputes'}</p>
      <h1 className="text-3xl font-semibold tracking-tight text-ink">{operations ? 'Dispute operations' : 'Transfer disputes'}</h1>
      {notice && (
        <div role="status" className="rounded-2xl border border-line bg-[#f6f1e6] px-4 py-3 text-sm text-ink">
          <p>{notice}</p>
          <TraceLink traceId={noticeTrace} className="mt-1" />
        </div>
      )}
      {transferId && !filed && (
        <section className="rounded-3xl border border-line bg-surface p-5">
          <h2 className="font-semibold">Dispute transfer #{transferId}</h2>
          <DisputeForm label="Reason" limit={500} submitLabel="File dispute" onSubmit={async reason => {
            const { data: dispute, traceId } = await requestDisputesTraced<Dispute>(prefix, { transferId, reason });
            setNotice(`Dispute #${dispute.id} is on file.`, traceId);
            setFiled(true);
            reload();
          }} />
        </section>
      )}
      {loading && <p role="status">Loading disputes…</p>}
      {error && <p role="alert" className="text-red-700">{error}</p>}
      {!loading && !error && items.length === 0 && (
        <p className="rounded-3xl border border-dashed border-line bg-surface px-6 py-12 text-center text-ink/70">No disputes to display.</p>
      )}
      {!loading && !error && items.map(item => (
        <article key={item.id} className="space-y-2 rounded-3xl border border-line bg-surface p-5">
          <h2 className="font-semibold">Dispute #{item.id} · Transfer #{item.transferId}</h2>
          <p>{item.status === 'OPEN' ? 'Open' : item.status === 'ESCALATED' ? 'Escalated' : item.status === 'WITHDRAWN' ? 'Withdrawn' : 'Resolved'}</p>
          <p className="text-sm text-ink/70">Filed {new Date(item.createdAt).toLocaleString()}</p>
          <p className="whitespace-pre-wrap break-words">{item.reason}</p>
          {item.resolution && <p className="whitespace-pre-wrap break-words"><strong>Resolution</strong><br />{item.resolution}</p>}
          {item.evidenceEnabled && <p className="text-sm">{{
            OPERATOR_REVIEW: 'Operator review',
            WAITING_FOR_EVIDENCE: 'Waiting for evidence',
            AWAITING_APPROVAL: 'Awaiting second operator approval',
            CLOSED: 'Investigation closed',
          }[item.investigationStage]}</p>}
          {item.evidenceRequest && (
            <section className="space-y-2">
              <h3 className="font-medium">Evidence request</h3>
              <p className="whitespace-pre-wrap break-words">{item.evidenceRequest.prompt}</p>
              <p className="text-sm">Due {new Date(item.evidenceRequest.deadline).toLocaleString()}</p>
              {item.evidenceRequest.response && <p className="whitespace-pre-wrap break-words">
                <strong>Customer response</strong><br />{item.evidenceRequest.response}
              </p>}
              {!operations && item.investigationStage === 'WAITING_FOR_EVIDENCE' && (
                <DisputeForm label="Written response" limit={2000} submitLabel="Send response" onSubmit={async (text, key) => {
                  await requestDisputes(`${prefix}/${item.id}/evidence-requests/${item.evidenceRequest!.id}/response`, { text }, undefined, key);
                  reload();
                }} />
              )}
            </section>
          )}
          {operations && item.evidenceEnabled && !item.evidenceRequest && (
            <DisputeForm label="Evidence request" limit={2000} submitLabel="Request evidence" onSubmit={async (text, key) => {
              await requestDisputes(`${prefix}/${item.id}/evidence-requests`, { text }, undefined, key);
              reload();
            }} />
          )}
          {!operations && item.status === 'OPEN' && (
            <Button type="button" variant="secondary" onClick={async () => {
              setError('');
              try {
                const dispute = await withdrawDispute(item.id);
                setNotice(`Dispute #${dispute.id} was withdrawn.`);
                reload();
              } catch (failure) {
                setError(failure instanceof Error ? failure.message : 'Could not withdraw the dispute');
              }
            }}>Withdraw dispute</Button>
          )}
          {operations && item.pendingResolution && (
            <PendingApproval dispute={item} operatorId={user?.id} onStale={message => { setNotice(message); reload(); }} onDecided={decision => {
              const own = item.pendingResolution?.proposedBy === user?.id;
              setNotice(decision === 'approve'
                ? `Dispute #${item.id} was resolved with the approved resolution.`
                : own
                  ? `Your proposal for dispute #${item.id} was withdrawn. The dispute stays open.`
                  : `The proposal for dispute #${item.id} was rejected. The dispute stays open.`);
              setPage(1);
              reload();
            }} />
          )}
          {operations && !item.pendingResolution && (
            <DisputeForm label="Resolution summary" limit={2000} submitLabel="Resolve dispute" onSubmit={async resolution => {
              const { data: result, traceId } = await requestDisputesTraced<Dispute>(`${prefix}/${item.id}/resolve`, { resolution });
              setNotice(result.pendingResolution && result.status !== 'RESOLVED'
                ? `Resolution for dispute #${item.id} was proposed. A different operator must approve it before the dispute closes.`
                : `Dispute #${item.id} was resolved.`, traceId);
              setPage(1);
              reload();
            }} />
          )}
        </article>
      ))}
      {!loading && !error && operations && (page > 1 || hasMore) && (
        <nav className="flex items-center gap-3" aria-label="Dispute pages">
          <Button variant="secondary" disabled={page === 1} onClick={() => { setLoading(true); setPage(page - 1); }}>Previous</Button>
          <span>Page {page}</span>
          <Button variant="secondary" disabled={!hasMore} onClick={() => { setLoading(true); setPage(page + 1); }}>Next</Button>
        </nav>
      )}
      {!loading && <Button variant="secondary" onClick={reload}>Refresh disputes</Button>}
    </div>
  );
}

export default function DisputePage({ operations = false, transferId }: { operations?: boolean; transferId?: number }) {
  return (
    // No role gate: disputes-service authorizes operators by user ID (DISPUTES_OPERATOR_IDS), not by
    // role, so a USER-role operator must still reach this page. The API answers 403 to everyone else.
    <ProtectedRoute>
      <AuthenticatedLayout>
        <Cases operations={operations} transferId={transferId} />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}
