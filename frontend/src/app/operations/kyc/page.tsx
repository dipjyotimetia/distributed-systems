'use client';

import { useEffect, useState } from 'react';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import Button from '@/components/ui/Button';
import PageHeader from '@/components/ui/PageHeader';
import StatusPill from '@/components/ui/StatusPill';
import { apiFetch } from '@/lib/api/fetch';
import { useAuth } from '@/lib/auth/context';

type Item = {
  id: string;
  fullName: string;
  documentReference: string;
  pendingApproval?: boolean;
  // int64 fields arrive as JSON strings.
  proposedBy?: string | number;
  proposedAt?: string;
};

const SELF_APPROVAL_MESSAGE =
  'You proposed this approval, so a different operator must approve it. Use Withdraw to take it back.';

function failureMessage(status: number, message: unknown, fallback: string) {
  const text = typeof message === 'string' && message ? message : fallback;
  if (status === 403 && /different operator/i.test(text)) {
    return SELF_APPROVAL_MESSAGE;
  }
  return text;
}

function formatProposedAt(value?: string) {
  if (!value) return '';
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString();
}

export default function KycQueuePage() {
  return (
    <ProtectedRoute>
      <AuthenticatedLayout>
        <Queue />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}

function Queue() {
  const { user } = useAuth();
  const [items, setItems] = useState<Item[]>([]);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const [decidingId, setDecidingId] = useState<string | null>(null);

  async function load() {
    setError('');
    setLoading(true);
    try {
      const response = await apiFetch('/api/v1/operations/kyc');
      const body = await response.json().catch(() => ({}));
      if (!response.ok) setError(body.message || 'Queue unavailable');
      else setItems(body.cases || []);
    } catch {
      setError('Queue unavailable');
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    let active = true;

    async function loadQueue() {
      try {
        const response = await apiFetch('/api/v1/operations/kyc');
        const body = await response.json().catch(() => ({}));
        if (!active) return;
        if (!response.ok) setError(body.message || 'Queue unavailable');
        else setItems(body.cases || []);
      } catch {
        if (active) setError('Queue unavailable');
      } finally {
        if (active) setLoading(false);
      }
    }

    void loadQueue();
    return () => {
      active = false;
    };
  }, []);

  async function decide(caseId: string, approve: boolean) {
    setDecidingId(caseId);
    setError('');
    try {
      const response = await apiFetch('/api/v1/operations/kyc', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ caseId, approve }),
      });
      if (!response.ok) {
        const body = await response.json().catch(() => ({}));
        setError(
          failureMessage(response.status, body.message, 'Decision failed'),
        );
      } else {
        await load();
      }
    } catch {
      setError('Decision failed');
    } finally {
      setDecidingId(null);
    }
  }

  const awaiting = items.filter(item => item.pendingApproval);
  const review = items.filter(item => !item.pendingApproval);

  return (
    <section className='mx-auto max-w-3xl space-y-4'>
      <PageHeader
        eyebrow='Operations'
        title='KYC review queue'
        description='Approve or reject identity applications waiting for an operator. High-risk approvals need a second operator.'
        actions={
          <Button variant='outline' onClick={load} isLoading={loading}>
            Refresh queue
          </Button>
        }
      />
      {error && (
        <p
          role='alert'
          className='rounded-2xl border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800'
        >
          {error}
        </p>
      )}
      {loading && items.length === 0 && (
        <p role='status' className='text-sm text-ink/70'>
          Loading queue...
        </p>
      )}
      {!loading && !error && items.length === 0 && (
        <p className='rounded-3xl border border-dashed border-line bg-surface px-6 py-12 text-center text-ink/70'>
          No identity applications are waiting.
        </p>
      )}
      {awaiting.length > 0 && (
        <div className='space-y-3'>
          <h2 className='text-lg font-medium text-ink'>
            Awaiting second approval
          </h2>
          <ul aria-label='Awaiting second approval' className='space-y-3'>
            {awaiting.map(item => {
              const own =
                user != null && String(item.proposedBy) === String(user.id);
              return (
                <li
                  key={item.id}
                  className='rounded-3xl border border-amber-200 bg-surface p-5'
                >
                  <div className='flex items-center justify-between gap-3'>
                    <p className='font-medium text-ink'>{item.fullName}</p>
                    <StatusPill
                      status='PENDING'
                      label='Awaiting second approval'
                    />
                  </div>
                  <p className='mt-1 text-sm text-ink/70'>
                    {item.documentReference}
                  </p>
                  <p className='mt-1 text-sm text-ink/70'>
                    Proposed by {own ? 'you' : `operator ${item.proposedBy}`}
                    {item.proposedAt
                      ? ` on ${formatProposedAt(item.proposedAt)}`
                      : ''}
                  </p>
                  <div className='mt-4 flex gap-2'>
                    {own ? (
                      <Button
                        type='button'
                        variant='outline'
                        isLoading={decidingId === item.id}
                        onClick={() => decide(item.id, false)}
                      >
                        Withdraw
                      </Button>
                    ) : (
                      <>
                        <Button
                          type='button'
                          isLoading={decidingId === item.id}
                          onClick={() => decide(item.id, true)}
                        >
                          Approve
                        </Button>
                        <Button
                          type='button'
                          variant='outline'
                          disabled={decidingId === item.id}
                          onClick={() => decide(item.id, false)}
                        >
                          Reject
                        </Button>
                      </>
                    )}
                  </div>
                </li>
              );
            })}
          </ul>
        </div>
      )}
      {review.length > 0 && (
        <div className='space-y-3'>
          {awaiting.length > 0 && (
            <h2 className='text-lg font-medium text-ink'>Awaiting review</h2>
          )}
          <ul aria-label='Awaiting review' className='space-y-3'>
            {review.map(item => (
              <li
                key={item.id}
                className='rounded-3xl border border-line bg-surface p-5'
              >
                <p className='font-medium text-ink'>{item.fullName}</p>
                <p className='mt-1 text-sm text-ink/70'>
                  {item.documentReference}
                </p>
                <div className='mt-4 flex gap-2'>
                  <Button
                    type='button'
                    isLoading={decidingId === item.id}
                    onClick={() => decide(item.id, true)}
                  >
                    Approve
                  </Button>
                  <Button
                    type='button'
                    variant='outline'
                    disabled={decidingId === item.id}
                    onClick={() => decide(item.id, false)}
                  >
                    Reject
                  </Button>
                </div>
              </li>
            ))}
          </ul>
        </div>
      )}
    </section>
  );
}
