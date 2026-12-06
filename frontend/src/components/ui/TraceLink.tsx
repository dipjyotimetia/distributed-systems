import { jaegerTraceUrl } from '@/lib/tracing';

/**
 * "Trace: 4bf92f35 — open in Jaeger". Shows which distributed trace a request joined, so the
 * hops behind one click (gateway, services, Kafka, Temporal) can be followed in Jaeger.
 */
export default function TraceLink({
  traceId,
  className = '',
}: {
  traceId?: string | null;
  className?: string;
}) {
  if (!traceId) return null;
  return (
    <p className={`text-xs text-ink/60 ${className}`.trim()}>
      Trace: <span className="font-mono">{traceId.slice(0, 8)}</span> —{' '}
      <a
        href={jaegerTraceUrl(traceId)}
        target="_blank"
        rel="noopener noreferrer"
        className="font-medium text-brass underline hover:text-ink"
        title={`Trace ${traceId}`}
      >
        open in Jaeger
      </a>
    </p>
  );
}
