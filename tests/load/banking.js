// k6 load test for the banking stack. See docs/load-testing.md.
//
//   BASE_URL=http://localhost:8080 PROFILE=smoke k6 run tests/load/banking.js
//
// Journeys: login, account read, transfer (with Idempotency-Key, replaying every
// fifth accepted key) and statement export. setup() creates the synthetic users;
// teardown() asserts that no money was created or lost.
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import {
  BASE_URL, PROFILE, USER_POOL, INITIAL_BALANCE, TRANSFER_AMOUNT, SLO, scenarios,
} from './lib/config.js';
import {
  authHeaders, newKey, apiLogin, tokenOf, createSyntheticUser, balanceOf,
} from './lib/api.js';

const journeys = ['login', 'account_read', 'transfer', 'statement_export'];
const errors = {};
const duration = {};
for (const name of journeys) {
  errors[name] = new Rate(`journey_errors_${name}`);
  duration[name] = new Trend(`journey_duration_${name}`, true);
}
const transfersAccepted = new Counter('transfers_accepted');
// Insufficient funds and other business rejections are valid behaviour, so they
// are counted separately from errors.
const transfersRejected = new Counter('transfers_rejected_business');
const replayMatches = new Rate('idempotent_replay_matches');
const ledgerConserved = new Rate('ledger_conserved');

const thresholds = {
  // Correctness: replays return the original transaction and money is conserved.
  idempotent_replay_matches: ['rate==1'],
  ledger_conserved: ['rate==1'],
};
const p95 = {
  login: SLO.loginP95,
  account_read: SLO.readP95,
  transfer: SLO.transferP95,
  statement_export: SLO.statementP95,
};
for (const name of journeys) {
  // Error budget: share of journey iterations that did not behave as specified.
  thresholds[`journey_errors_${name}`] = [`rate<${SLO.errorRate}`];
  // Latency SLO per journey.
  thresholds[`journey_duration_${name}`] = [`p(95)<${p95[name]}`];
}

export const options = {
  scenarios: scenarios(),
  thresholds,
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const runId = Date.now().toString(36);
  const users = [];
  for (let i = 0; i < USER_POOL; i++) {
    users.push(createSyntheticUser(runId, i));
  }
  const initialTotal = USER_POOL * 2 * INITIAL_BALANCE;
  console.log(`profile=${PROFILE} base=${BASE_URL} users=${USER_POOL} initialTotal=${initialTotal}`);
  return { runId, users, initialTotal };
}

function pick(data) {
  return data.users[(exec.vu.idInTest - 1) % data.users.length];
}

function jsonField(res, field) {
  try {
    return res.json(field);
  } catch (e) {
    return undefined;
  }
}

// Fresh login for a pool user: exercises credential verification and token issue.
export function login(data) {
  const res = apiLogin(pick(data).username);
  duration.login.add(res.timings.duration);
  errors.login.add(!check(res, {
    'login 200': (r) => r.status === 200,
    'login returns token': (r) => !!tokenOf(r),
  }));
}

export function account_read(data) {
  const user = pick(data);
  const accountId = user.accounts[exec.scenario.iterationInTest % user.accounts.length];
  const res = http.get(`${BASE_URL}/api/v1/accounts/${accountId}`, {
    headers: authHeaders(user.token),
    tags: { journey: 'account_read' },
  });
  duration.account_read.add(res.timings.duration);
  errors.account_read.add(!check(res, {
    'account read 200': (r) => r.status === 200,
    'account read returns the requested account': (r) => Number(jsonField(r, 'id')) === accountId,
  }));
}

export function transfer(data) {
  const user = pick(data);
  const iteration = exec.scenario.iterationInTest;
  const [from, to] = iteration % 2 === 0
    ? [user.accounts[0], user.accounts[1]]
    : [user.accounts[1], user.accounts[0]];
  const body = JSON.stringify({
    fromAccountId: from, toAccountId: to, amount: TRANSFER_AMOUNT, description: 'k6 load transfer',
  });
  const params = {
    headers: authHeaders(user.token, { 'Idempotency-Key': newKey('k6') }),
    tags: { journey: 'transfer' },
  };
  const res = http.post(`${BASE_URL}/api/v1/transactions/transfer`, body, params);
  duration.transfer.add(res.timings.duration);

  if (res.status === 400) {
    transfersRejected.add(1);
    errors.transfer.add(false);
    return;
  }
  const accepted = check(res, { 'transfer 201': (r) => r.status === 201 });
  errors.transfer.add(!accepted);
  if (!accepted) {
    return;
  }
  transfersAccepted.add(1);

  // Replay every fifth accepted key: the service must answer with the original
  // transaction. A second posting would break ledger_conserved in teardown.
  if (iteration % 5 === 0) {
    const firstId = jsonField(res, 'id');
    const replay = http.post(`${BASE_URL}/api/v1/transactions/transfer`, body, params);
    replayMatches.add(
      firstId !== undefined && [200, 201].includes(replay.status) && jsonField(replay, 'id') === firstId,
    );
  }
}

export function statement_export(data) {
  const user = pick(data);
  const res = http.post(`${BASE_URL}/api/v1/accounts/${user.accounts[0]}/export-statement`, null, {
    headers: authHeaders(user.token),
    tags: { journey: 'statement_export' },
    timeout: '30s',
  });
  duration.statement_export.add(res.timings.duration);
  errors.statement_export.add(!check(res, {
    'statement export 200': (r) => r.status === 200,
    'statement is exported': (r) => jsonField(r, 'status') === 'exported',
  }));
}

export function teardown(data) {
  // Every transfer moves money between two accounts of the same customer, so the
  // pool total must equal what setup() deposited, whatever the failure mix was.
  let total = 0;
  for (const user of data.users) {
    for (const accountId of user.accounts) {
      const balance = balanceOf(user, accountId);
      if (balance === null) {
        console.error(`could not read balance of account ${accountId}`);
        ledgerConserved.add(false);
        return;
      }
      total += balance;
    }
  }
  const conserved = Math.abs(total - data.initialTotal) < 0.005;
  if (!conserved) {
    console.error(`ledger not conserved: expected ${data.initialTotal}, found ${total}`);
  }
  ledgerConserved.add(conserved);
}
