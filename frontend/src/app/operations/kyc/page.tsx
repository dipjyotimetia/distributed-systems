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

type Action =
  | 'APPROVE'
  | 'REJECT'
  | 'WITHDRAW_PROPOSAL'
  | 'APPROVE_PROPOSAL'
  | 'REJECT_PROPOSAL';

const SELF_APPROVAL_MESSAGE =
  'You proposed this approval, so a different operator must approve it. Use Withdraw to take it back.';
const STALE_MESSAGE = 'This case changed since you loaded it';

// 409 is FAILED_PRECONDITION (the case is no longer in the state the action
// needs); 403 on approving a proposal is PERMISSION_DENIED (self-approval).
function failureMessage(status: number, action: Action, message: unknown) {
  if (status === 409) return STALE_MESSAGE;
  if (status === 403 && action === 'APPROVE_PROPOSAL') {
    return SELF_APPROVAL_MESSAGE;
  }
  return typeof message === 'string' && message ? message : 'Decision failed';
}

type QueueResult = { items: Item[] | null; error: string };

async function fetchQueue(): Promise<QueueResult> {
  try {
    const response = await apiFetch('/api/v1/operations/kyc');
    const body = await response.json().catch(() => ({}));
    if (!response.ok) {
      return { items: null, error: body.message || 'Queue unavailable' };
    }
    return { items: body.cases || [], error: '' };
  } catch {
    return { items: null, error: 'Queue unavailable' };
  }
}

function formatProposedAt(value?: string) {
  if (!value) return '';
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString();
}

export default function KycQueuePage() {
  return (
    // No role gate: kyc-service authorizes operators by user ID (KYC_OPERATOR_IDS), not by role.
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

  function apply(result: QueueResult, notice = '') {
    if (result.items) setItems(result.items);
    setError(result.error || notice);
    setLoading(false);
  }

  async function load(notice = '') {
    setLoading(true);
    apply(await fetchQueue(), notice);
  }

  useEffect(() => {
    let active = true;
    void fetchQueue().then(result => {
      if (active) apply(result);
    });
    return () => {
      active = false;
    };
  }, []);

  async function decide(item: Item, action: Action) {
    const proposal = action.endsWith('PROPOSAL');
    setDecidingId(item.id);
    setError('');
    try {
      const response = await apiFetch('/api/v1/operations/kyc', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({
          caseId: item.id,
          approve: action === 'APPROVE' || action === 'APPROVE_PROPOSAL',
          action,
          ...(proposal ? { expectedProposedBy: item.proposedBy } : {}),
        }),
      });
      if (response.ok) {
        await load();
      } else {
        const body = await response.json().catch(() => ({}));
        // Reload so buttons for a case that changed disappear.
        await load(failureMessage(response.status, action, body.message));
      }
    } catch {
      setError('Decision failed');
    } finally {
      setDecidingId(null);
    }
  }

  const busy = decidingId !== null;
  const awaiting = items.filter(item => item.pendingApproval);
  const review = items.filter(item => !item.pendingApproval);

  return (
    <section className='mx-auto max-w-3xl space-y-4'>
      <PageHeader
        eyebrow='Operations'
        title='KYC review queue'
        description='Approve or reject identity applications waiting for an operator. High-risk approvals need a second operator.'
        actions={
          <Button variant='outline' onClick={() => load()} isLoading={loading}>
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
                        aria-label={`Withdraw proposal for ${item.fullName}`}
                        isLoading={decidingId === item.id}
                        disabled={busy}
                        onClick={() => decide(item, 'WITHDRAW_PROPOSAL')}
                      >
                        Withdraw
                      </Button>
                    ) : (
                      <>
                        <Button
                          type='button'
                          aria-label={`Approve ${item.fullName}`}
                          isLoading={decidingId === item.id}
                          disabled={busy}
                          onClick={() => decide(item, 'APPROVE_PROPOSAL')}
                        >
                          Approve
                        </Button>
                        <Button
                          type='button'
                          variant='outline'
                          aria-label={`Reject proposal for ${item.fullName}`}
                          disabled={busy}
                          onClick={() => decide(item, 'REJECT_PROPOSAL')}
                        >
                          Reject proposal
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
                    aria-label={`Approve ${item.fullName}`}
                    isLoading={decidingId === item.id}
                    disabled={busy}
                    onClick={() => decide(item, 'APPROVE')}
                  >
                    Approve
                  </Button>
                  <Button
                    type='button'
                    variant='outline'
                    aria-label={`Reject ${item.fullName}`}
                    disabled={busy}
                    onClick={() => decide(item, 'REJECT')}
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
