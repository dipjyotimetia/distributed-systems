'use client';

import Link from 'next/link';
import Button from '@/components/ui/Button';
import TraceLink from '@/components/ui/TraceLink';
import type { useMovement } from '@/lib/api/movements';

// Pending reason codes from the movements API, described as the stage the saga is waiting in.
const pendingStages: Record<string, string> = {
  SCREENING_UNAVAILABLE: 'Waiting for fraud screening',
  LEDGER_UNRESOLVED: 'Waiting for the ledger to confirm the posting',
  LIMIT_BUSY: 'Waiting for the limit check',
};

function humanize(code: string) {
  return code.toLowerCase().replaceAll('_', ' ');
}

export default function MovementStatus({ movement }: { movement: ReturnType<typeof useMovement> }) {
  const outcome = movement.submission?.outcome;
  const status = outcome?.status;
  const stage =
    status === 'PENDING' && outcome?.reasonCode
      ? (pendingStages[outcome.reasonCode] ?? humanize(outcome.reasonCode))
      : undefined;
  return (
    <div className="mb-6 space-y-2" role="status" aria-live="polite">
      {movement.failure && <p className="text-sm text-red-800">{movement.failure}</p>}
      {movement.signedOut && (
        <Link href="/login" className="text-sm font-medium text-brass underline hover:text-ink">
          Sign in again
        </Link>
      )}
      {movement.submission && (
        <div className="space-y-2 rounded-2xl border border-line bg-surface p-4 text-sm text-ink">
          <p>
            {status === 'POSTED'
              ? 'Movement posted.'
              : status === 'REJECTED'
                ? 'Movement rejected.'
                : status === 'PENDING'
                  ? 'Movement accepted and awaiting posting.'
                  : 'Confirming your movement request.'}
          </p>
          {outcome && <p className="break-all">Reference {outcome.id}</p>}
          {stage && <p>Stage: {stage}</p>}
          {status !== 'PENDING' && outcome?.reasonCode && <p>{humanize(outcome.reasonCode)}</p>}
          {status === 'PENDING' && (
            <p className="text-ink/70">
              Settlement is asynchronous: the movement is recorded and the posting completes in the
              background. This page checks again automatically.
            </p>
          )}
          <TraceLink traceId={movement.submission.traceId} />
          {status && status !== 'PENDING' && (
            <Button type="button" variant="outline" onClick={movement.startNew}>
              Start a new movement
            </Button>
          )}
        </div>
      )}
    </div>
  );
}
