import type { HeldAiReview } from '@/lib/api/agent';

const riskStyles: Record<string, string> = {
  LOW: 'bg-emerald-50 text-emerald-800',
  MEDIUM: 'bg-amber-50 text-amber-900',
  HIGH: 'bg-red-50 text-red-800',
};

const recommendations: Record<string, string> = {
  RELEASE: 'Release',
  REJECT: 'Reject',
  ESCALATE: 'Escalate for a second look',
};

/** Read-only advisory view of the AI review. It never releases or rejects anything. */
export default function AiReviewPanel({
  review,
}: {
  review: HeldAiReview | null | undefined;
}) {
  return (
    <section
      aria-labelledby='ai-review-heading'
      className='space-y-3 rounded-2xl border border-line bg-[#f6f1e6] p-4'
    >
      <div className='flex flex-wrap items-center justify-between gap-2'>
        <h3 id='ai-review-heading' className='font-semibold text-ink'>
          AI review
        </h3>
        <p className='text-xs font-medium uppercase tracking-wide text-ink/70'>
          Advisory — the decision is yours
        </p>
      </div>
      {review === undefined && (
        <p role='status' className='text-sm text-ink/70'>
          Loading AI review…
        </p>
      )}
      {review === null && (
        <p role='status' className='text-sm text-ink/70'>
          No AI review yet
        </p>
      )}
      {review && (
        <>
          <div className='flex flex-wrap items-center gap-2 text-sm'>
            <span
              className={`inline-flex rounded-full px-2.5 py-1 text-xs font-medium ${riskStyles[review.riskLevel] ?? 'bg-stone-100 text-stone-700'}`}
            >
              {review.riskLevel} risk
            </span>
            <span className='text-ink'>
              Suggested:{' '}
              {recommendations[review.recommendation] ?? review.recommendation}
            </span>
          </div>
          <p className='whitespace-pre-wrap text-sm text-ink'>
            {review.summary}
          </p>
          {review.indicators.length > 0 && (
            <ul className='space-y-1 text-sm'>
              {review.indicators.map(indicator => (
                <li key={indicator.code}>
                  <span className='font-medium'>
                    {indicator.code.toLowerCase().replaceAll('_', ' ')}
                  </span>
                  : {indicator.detail}
                </li>
              ))}
            </ul>
          )}
          <p className='text-xs text-ink/60'>
            Reviewed {new Date(review.updatedAt).toLocaleString()}
            {review.model ? ` · ${review.model}` : ''}
          </p>
        </>
      )}
    </section>
  );
}
