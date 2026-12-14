// Run configuration. Everything comes from environment variables (k6 `__ENV`), so the same
// scripts run unchanged from the Makefile, CI, or a locally installed k6.
//
// Threshold values here are STARTING VALUES to calibrate: run the scenarios against your
// environment, then tighten or relax them with the *_MS variables below (or in this file).

declare const __ENV: Record<string, string | undefined>;

export function str(name: string, fallback: string): string {
  const value = __ENV[name];
  return value === undefined || value === '' ? fallback : value;
}

export function num(name: string, fallback: number): number {
  const raw = __ENV[name];
  if (raw === undefined || raw === '') return fallback;
  const parsed = Number(raw);
  if (!Number.isFinite(parsed)) throw new Error(`${name} must be a number, got "${raw}"`);
  return parsed;
}

export function bool(name: string, fallback: boolean): boolean {
  const raw = __ENV[name];
  if (raw === undefined || raw === '') return fallback;
  return ['1', 'true', 'yes', 'on'].includes(raw.toLowerCase());
}

function list(name: string, fallback: number[]): number[] {
  const raw = __ENV[name];
  if (raw === undefined || raw === '') return fallback;
  const values = raw.split(',').map((part) => Number(part.trim()));
  if (values.some((value) => !Number.isFinite(value) || value <= 0)) {
    throw new Error(`${name} must be a comma-separated list of positive numbers, got "${raw}"`);
  }
  return values;
}

/** "500.00" -> 50000. Exact integer cents: money is never carried as a float in these scripts. */
export function toCents(amount: string | number): number {
  if (typeof amount === 'number') return Math.round(amount * 100);
  const match = /^(-?)(\d+)(?:\.(\d{1,2}))?$/.exec(amount.trim());
  if (!match) throw new Error(`Not a money amount: "${amount}"`);
  const cents = Number(match[2]) * 100 + Number((match[3] ?? '').padEnd(2, '0') || '0');
  return match[1] === '-' ? -cents : cents;
}

/** 50000 -> "500.00" (the string form `money.amount` requires). */
export function fromCents(cents: number): string {
  const sign = cents < 0 ? '-' : '';
  const abs = Math.abs(Math.round(cents));
  return `${sign}${Math.floor(abs / 100)}.${String(abs % 100).padStart(2, '0')}`;
}

const seedAmount = str('SEED_AMOUNT', '500.00');

export const config = {
  // --- targets -------------------------------------------------------------------------
  baseUrl: str('BASE_URL', 'http://localhost:8080').replace(/\/+$/, ''),
  // An explicit empty PROMETHEUS_URL disables the Prometheus backlog assertions.
  prometheusUrl: (__ENV.PROMETHEUS_URL === undefined ? 'http://localhost:9090' : __ENV.PROMETHEUS_URL).replace(/\/+$/, ''),

  // --- fixtures ------------------------------------------------------------------------
  // Setup opens the accounts in this currency (accounts-service defaults to AUD when none is given;
  // AUD is mandatory for outbound payments). Movements must use the account's currency, otherwise
  // they are rejected CURRENCY_MISMATCH.
  currency: str('CURRENCY', 'USD'),
  // Seed deposit per account. Fraud denies deposits over 1000, so keep this small.
  seedCents: toCents(seedAmount),
  password: str('PASSWORD', 'Perf-Test-Pass-1!'),
  setupBatch: num('SETUP_BATCH', 10),

  // --- traffic shape -------------------------------------------------------------------
  vus: num('VUS', 2),
  duration: str('DURATION', '1m'),
  rate: num('RATE', 20), // load: peak iterations per second
  rampUp: str('RAMP_UP', '1m'),
  hold: str('HOLD', '3m'),
  rampDown: str('RAMP_DOWN', '30s'),
  preAllocatedVus: num('PRE_VUS', 20),
  maxVus: num('MAX_VUS', 40),
  users: num('USERS', 0), // 0 = scenario default
  stepRates: list('STEP_RATES', [10, 20, 30, 45, 60, 80]), // stress: iterations/s per step
  stepSeconds: num('STEP_SECONDS', 60),
  // Smallest gap between two requests of one VU, only for constant-VU scenarios. The gateway
  // allows 10 req/s per user (burst 20); one VU owns one user, so pacing keeps it unthrottled.
  paceMs: num('PACE_MS', 150),
  thinkSeconds: num('THINK_SECONDS', 0.5),

  // --- movement outcome polling --------------------------------------------------------
  pollTimeoutMs: num('POLL_TIMEOUT_MS', 10000),
  pollIntervalMs: num('POLL_INTERVAL_MS', 300),
  pollOutcome: bool('POLL_OUTCOME', true),

  // --- teardown ------------------------------------------------------------------------
  drainTimeoutSeconds: num('DRAIN_TIMEOUT_S', 120),
  maxOldestSeconds: num('MAX_OLDEST_SECONDS', 120), // mirrors config/money-movement-alerts.yml
  requirePrometheus: bool('REQUIRE_PROMETHEUS', true),

  // --- statements ----------------------------------------------------------------------
  statementTimeoutMs: num('STATEMENT_TIMEOUT_MS', 30000),
  statementPollMs: num('STATEMENT_POLL_MS', 250),

  // --- thresholds (starting values, calibrate) -----------------------------------------
  readP95Ms: num('READ_P95_MS', 300),
  submitP95Ms: num('SUBMIT_P95_MS', 800),
  postedP95Ms: num('POSTED_P95_MS', 5000),
  statementReadyP95Ms: num('STATEMENT_READY_P95_MS', 10000),
  statementCreateP95Ms: num('STATEMENT_CREATE_P95_MS', 1000),
  statementDownloadP95Ms: num('STATEMENT_DOWNLOAD_P95_MS', 2000),
};

/** Movement amounts. Small on purpose: fraud denies amounts over 1000 and withdrawals over 500. */
export const amounts = {
  deposit: toCents('2.00'),
  withdrawal: toCents('2.00'),
  transferMin: toCents('0.50'),
  transferMax: toCents('5.00'),
};
