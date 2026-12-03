// Statement jobs: Temporal throughput.
//
// POST /api/v2/accounts/{id}/statement-jobs starts the statementExportV1 workflow on the
// accounts-statement-exports task queue (statement-worker). The job is polled until READY and
// then downloaded. statement_job_ready_ms is the time from the POST to READY: queue wait plus
// workflow execution, which is the number that shows Temporal and the worker keeping up.
//
// Requires the statement-worker service. setup() runs one job first and fails with a clear
// message if none reaches READY.
//
// Period: [posting_coverage.starts_at, a server timestamp taken at setup minus 1 s]. The API
// returns 422 for a start before posting coverage or an end in the future; the start is the
// coverage start that /api/v2/accounts/{id}/balances reports, and a fixed end in the past can
// never drift into the future. No movements run in this scenario, so each statement's closing
// balance is exactly the seed.
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { config, num, toCents } from './lib/config.ts';
import { readExactBalances } from './lib/accounts.ts';
import { provisionUsers, type Fixtures, type PerfUser } from './lib/fixtures.ts';
import { get, json, post, type Res } from './lib/http.ts';
import { statementJobReadyMs, statementJobsFailed, statementJobsReady } from './lib/metrics.ts';
import { verifyCorrectness } from './lib/reconcile.ts';
import { commonThresholds } from './lib/thresholds.ts';

const vus = num('VUS', 5);
const users = config.users || vus;

export const options = {
  scenarios: {
    statements: {
      executor: 'ramping-vus',
      startVUs: 1,
      stages: [
        { target: vus, duration: config.rampUp },
        { target: vus, duration: config.hold },
        { target: 0, duration: '15s' },
      ],
      gracefulRampDown: '40s',
      gracefulStop: '40s',
    },
  },
  thresholds: {
    http_req_failed: commonThresholds().http_req_failed,
    checks: commonThresholds().checks,
    rate_limited_responses: commonThresholds().rate_limited_responses,
    correctness_violations: commonThresholds().correctness_violations,
    // Starting values to calibrate.
    statement_job_ready_ms: [`p(95)<${config.statementReadyP95Ms}`],
    statement_jobs_failed: ['count==0'],
    'http_req_duration{op:statement_create}': [`p(95)<${config.statementCreateP95Ms}`],
    'http_req_duration{op:statement_download}': [`p(95)<${config.statementDownloadP95Ms}`],
  },
  setupTimeout: '10m',
  teardownTimeout: '10m',
};

interface StatementFixtures extends Fixtures {
  period: { start: string; end: string };
}

interface Job {
  id: string;
  status: string;
}

interface PeriodStatement {
  schemaVersion: number;
  accountId: number;
  currency: string;
  openingBalance: string;
  closingBalance: string;
  entries: Array<{ amount: string }>;
}

/** "2026-11-29T12:00:05.123456Z" -> "2026-11-29T12:00:04.000Z": whole seconds, one second back. */
function pastEnd(serverNow: string): string {
  if (!/(Z|[+-]00:?00)$/.test(serverNow)) throw new Error(`setup failed: server time ${serverNow} is not UTC`);
  const seconds = Date.parse(`${serverNow.slice(0, 19)}Z`);
  if (Number.isNaN(seconds)) throw new Error(`setup failed: cannot parse server time ${serverNow}`);
  return new Date(seconds - 1000).toISOString();
}

function createJob(user: PerfUser, account: number, period: StatementFixtures['period'], paceMs?: number): { job: Job | null; response: Res } {
  const response = post(`/api/v2/accounts/${account}/statement-jobs`, {
    token: user.token,
    body: period,
    op: 'statement_create',
    name: 'POST /api/v2/accounts/{id}/statement-jobs',
    paceMs,
  });
  const job = response.status === 202 ? json<Job>(response) : null;
  return { job, response };
}

/** Polls until READY/FAILED/EXPIRED or the timeout. Returns the final status. */
function waitForJob(user: PerfUser, account: number, jobId: string, startedAt: number, paceMs?: number): string {
  for (;;) {
    const response = get(`/api/v2/accounts/${account}/statement-jobs/${jobId}`, {
      token: user.token,
      op: 'statement_poll',
      name: 'GET /api/v2/accounts/{id}/statement-jobs/{jobId}',
      paceMs,
    });
    const status = response.status === 200 ? (json<Job>(response)?.status ?? 'UNKNOWN') : `HTTP_${response.status}`;
    if (status !== 'QUEUED') return status;
    if (Date.now() - startedAt >= config.statementTimeoutMs) return 'TIMEOUT';
    sleep(config.statementPollMs / 1000);
  }
}

export function setup(): StatementFixtures {
  const fixtures = provisionUsers(users);
  // Let every seed posting settle more than the 1 s safety margin before taking the period
  // end from the server clock, so the period is entirely in the past and includes all postings.
  sleep(2);
  const anchor = readExactBalances(fixtures.users[0].token, fixtures.users[0].accountA, 'setup_check', true);
  if (!anchor?.postingCoverageStart) {
    throw new Error('setup failed: /api/v2/accounts/{id}/balances did not report postingCoverageStart and asOf');
  }
  const period = { start: anchor.postingCoverageStart, end: pastEnd(anchor.asOf) };

  // One job end to end: proves the workflow worker is running before the load starts.
  const user = fixtures.users[0];
  const started = Date.now();
  const { job, response } = createJob(user, user.accountA, period);
  if (!job) {
    throw new Error(`setup failed: statement job rejected for period ${JSON.stringify(period)}: ${response.status} ${response.body}. 422 means the period starts before posting coverage or ends in the future.`);
  }
  const status = waitForJob(user, user.accountA, job.id, started);
  if (status !== 'READY') {
    throw new Error(`setup failed: statement job ended ${status} after ${Date.now() - started} ms. Is statement-worker running (queue accounts-statement-exports)?`);
  }
  return { ...fixtures, period };
}

export default function (data: StatementFixtures): void {
  const user = data.users[(exec.vu.idInTest - 1) % data.users.length];
  const account = exec.scenario.iterationInTest % 2 === 0 ? user.accountA : user.accountB;
  const pace = config.paceMs;

  const startedAt = Date.now();
  const { job, response } = createJob(user, account, data.period, pace);
  const created = check(response, {
    'statement job: 202 with an id': (r) => r.status === 202 && !!job?.id,
    'statement job: Location points at the job': (r) => (r.headers['Location'] ?? '').endsWith(`/statement-jobs/${job?.id}`),
  });
  if (!created || !job) return;

  const status = waitForJob(user, account, job.id, startedAt, pace);
  if (status !== 'READY') {
    statementJobsFailed.add(1, { status });
    check(null, { 'statement job reaches READY': () => false });
    return;
  }
  statementJobReadyMs.add(Date.now() - startedAt);
  statementJobsReady.add(1);

  const download = get(`/api/v2/accounts/${account}/statement-jobs/${job.id}/download`, {
    token: user.token,
    op: 'statement_download',
    name: 'GET /api/v2/accounts/{id}/statement-jobs/{jobId}/download',
    paceMs: pace,
  });
  const statement = download.status === 200 ? json<PeriodStatement>(download) : null;
  check(statement, {
    'statement download: 200 schema v2 for this account': (s) => s?.schemaVersion === 2 && s.accountId === account,
    'statement download: opening + entries = closing': (s) =>
      !!s && toCents(s.openingBalance) + s.entries.reduce((sum, entry) => sum + toCents(entry.amount), 0) === toCents(s.closingBalance),
    'statement download: closing balance is the seed (nothing moved)': (s) => !!s && toCents(s.closingBalance) === data.seedCents,
  });
}

export function teardown(data: StatementFixtures): void {
  // No movements ran, so every balance must still be the seed. The movement backlog is not
  // this scenario's concern, so the Prometheus assertions are left to smoke/load/stress.
  verifyCorrectness(data, { conserved: true, backlog: false });
}
