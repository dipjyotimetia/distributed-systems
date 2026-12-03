'use client';

import { useState } from 'react';
import Button from '@/components/ui/Button';
import {
  Dispute,
  ResolutionDecision,
  ResolutionDecisionError,
  decideResolution,
  decisionErrorMessage,
  formatMinor,
} from '@/lib/api/disputes';

/**
 * Four-eyes: a resolution proposed by one operator that waits for a different operator.
 * The proposer sees who must act next and can withdraw; anyone else can approve or reject.
 */
export default function PendingApproval({
  dispute,
  operatorId,
  onDecided,
  onStale,
}: {
  dispute: Dispute;
  /** The signed-in operator's user id; unknown while the profile loads. */
  operatorId?: number;
  onDecided: (decision: ResolutionDecision, dispute: Dispute) => void;
  /** The proposal is gone or changed (404/409): the caller should reload the queue and show the message. */
  onStale?: (message: string) => void;
}) {
  const [busy, setBusy] = useState<ResolutionDecision | null>(null);
  const [error, setError] = useState('');
  const pending = dispute.pendingResolution;
  if (!pending) return null;
  const ownProposal =
    operatorId !== undefined && pending.proposedBy === operatorId;

  async function decide(decision: ResolutionDecision) {
    setError('');
    setBusy(decision);
    try {
      onDecided(decision, await decideResolution(dispute.id, decision));
    } catch (failure) {
      const message = decisionErrorMessage(failure, decision);
      setError(message);
      if (
        failure instanceof ResolutionDecisionError &&
        (failure.status === 404 || failure.status === 409)
      ) {
        onStale?.(message);
      }
    } finally {
      setBusy(null);
    }
  }

  const declared = pending.amountMinor;
  const hasAmount =
    dispute.amountMinor !== undefined && dispute.currency !== undefined;
  return (
    <section
      className='space-y-2 rounded-2xl border border-brass bg-[#f6f1e6] p-4'
      aria-label={`Resolution awaiting approval for dispute ${dispute.id}`}
    >
      <h3 className='font-medium'>Resolution awaiting a second operator</h3>
      <p className='text-sm'>
        Proposed by operator #{pending.proposedBy}
        {ownProposal ? ' (you)' : ''} on{' '}
        {new Date(pending.proposedAt).toLocaleString()}
      </p>
      <p className='whitespace-pre-wrap break-words'>
        <strong>Proposed decision</strong>
        <br />
        {pending.resolution}
      </p>
      <p className='text-sm'>
        Transaction amount:{' '}
        {hasAmount
          ? formatMinor(dispute.amountMinor!, dispute.currency!)
          : 'not recorded for this dispute, so approval is always required'}
      </p>
      {declared !== undefined && declared !== dispute.amountMinor && (
        <p className='text-sm text-ink/70'>
          Amount declared by the proposer: {declared} (minor units). It is
          informational and does not affect who must approve.
        </p>
      )}
      {ownProposal ? (
        <p className='text-sm'>
          You proposed this resolution. A different operator must approve it
          before the dispute closes.
        </p>
      ) : (
        <p className='text-sm'>
          Approving closes the dispute with this resolution. Rejecting leaves it
          open.
        </p>
      )}
      {error && (
        <p role='alert' className='text-sm text-red-700'>
          {error}
        </p>
      )}
      <div className='flex flex-wrap gap-3'>
        {!ownProposal && (
          <Button
            type='button'
            disabled={busy !== null}
            isLoading={busy === 'approve'}
            onClick={() => void decide('approve')}
          >
            Approve resolution
          </Button>
        )}
        <Button
          type='button'
          variant='outline'
          disabled={busy !== null}
          isLoading={busy === 'reject'}
          onClick={() => void decide('reject')}
        >
          {ownProposal ? 'Withdraw proposal' : 'Reject proposal'}
        </Button>
      </div>
    </section>
  );
}
