// Backlog assertions against Prometheus. The two gauges are the ones the money-movement
// alerts watch (config/money-movement-alerts.yml); the metric names are the Micrometer meters
// `transactions.movements.oldest.pending.seconds` (CustomerMovements) and
// `transactions.outbox.oldest.seconds` (TransactionEventOutbox) with dots turned to underscores.
import http from 'k6/http';
import { sleep } from 'k6';
import { config } from './config.ts';
import { correctnessViolations } from './metrics.ts';

export const BACKLOG_METRICS = ['transactions_outbox_oldest_seconds', 'transactions_movements_oldest_pending_seconds'];

interface InstantQuery {
  status: string;
  data?: { result?: Array<{ metric: Record<string, string>; value: [number, string] }> };
}

/** Largest value across all series for the metric, null when Prometheus has none, undefined on error. */
export function queryMax(metric: string): number | null | undefined {
  const response = http.get(`${config.prometheusUrl}/api/v1/query?query=${encodeURIComponent(metric)}`, {
    tags: { op: 'teardown_prometheus', name: 'GET /api/v1/query' },
    // Judged by the backlog assertion below (which fails the run unless REQUIRE_PROMETHEUS=false),
    // not by http_req_failed, so an unreachable Prometheus is not counted twice.
    responseCallback: http.expectedStatuses({ min: 0, max: 599 }),
  });
  if (response.status !== 200) return undefined;
  let body: InstantQuery;
  try {
    body = response.json() as unknown as InstantQuery;
  } catch (_) {
    return undefined;
  }
  const series = body.data?.result ?? [];
  if (body.status !== 'success' || series.length === 0) return null;
  return Math.max(...series.map((entry) => Number(entry.value[1])));
}

/**
 * Polls until every backlog gauge is at or below the limit, or the drain budget is spent. The
 * gauges are sampled by the services every 0.5-1 s and scraped every 10 s, so a freshly
 * finished run needs a scrape or two before it reads clean; the bounded poll absorbs that and
 * any real backlog still draining.
 */
export function assertBacklogDrained(drainSeconds: number): boolean {
  if (!config.prometheusUrl) {
    console.warn('PROMETHEUS_URL is empty: skipping the outbox and pending-movement backlog assertions');
    return true;
  }
  const deadline = Date.now() + drainSeconds * 1000;
  const limit = config.maxOldestSeconds;
  const last: Record<string, string> = {};
  const healthy = new Set<string>();
  let sawData = false;
  for (;;) {
    for (const metric of BACKLOG_METRICS) {
      const value = queryMax(metric);
      if (value === undefined) last[metric] = `Prometheus at ${config.prometheusUrl} did not answer`;
      else if (value === null) last[metric] = 'no samples (is transactions-service scraped?)';
      else last[metric] = `${value.toFixed(1)} s`;
      if (typeof value === 'number') sawData = true;
      if (typeof value === 'number' && value <= limit) healthy.add(metric);
      else healthy.delete(metric);
    }
    if (healthy.size === BACKLOG_METRICS.length) {
      console.log(`backlog: ${BACKLOG_METRICS.map((metric) => `${metric}=${last[metric]}`).join(', ')} (limit ${limit} s)`);
      return true;
    }
    if (Date.now() >= deadline) break;
    sleep(5);
  }
  if (!sawData && !config.requirePrometheus) {
    console.warn(`Prometheus gave no backlog data (${JSON.stringify(last)}); REQUIRE_PROMETHEUS=false so the assertion is skipped`);
    return true;
  }
  for (const metric of BACKLOG_METRICS) {
    if (healthy.has(metric)) continue;
    correctnessViolations.add(1, { kind: 'backlog', metric });
    console.error(`backlog violation: ${metric} = ${last[metric]}, limit ${limit} s after ${drainSeconds} s of draining`);
  }
  return false;
}
