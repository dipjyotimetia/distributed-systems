import http from 'k6/http';
import { fail, sleep } from 'k6';
import { Counter } from 'k6/metrics';
import {
  BASE_URL, PASSWORD, INITIAL_BALANCE, SETUP_PAUSE_SECONDS, TOKEN_TTL_MS, MAX_RATE_LIMIT_RETRIES,
} from './config.js';

const JSON_HEADERS = { 'Content-Type': 'application/json' };

// Throttled (429) responses are the gateway doing its job, not a failure of the system
// under test: they are counted here and excluded from error rates and latency.
export const rateLimited = new Counter('rate_limited');

export function authHeaders(token, extra) {
  return Object.assign({ Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }, extra || {});
}

// 128-bit random id in the Idempotency-Key alphabet ([A-Za-z0-9._:-]).
export function newKey(prefix) {
  let id = '';
  for (let i = 0; i < 4; i++) {
    id += Math.floor(Math.random() * 0xffffffff).toString(16).padStart(8, '0');
  }
  return `${prefix}-${Date.now().toString(36)}-${id}`;
}

export function retryAfterSeconds(res) {
  const value = parseFloat(res.headers['Retry-After'] || res.headers['retry-after'] || '1');
  return Number.isNaN(value) ? 1 : Math.min(Math.max(value, 0.2), 10);
}

// Sends a request and, while the gateway answers 429, waits for Retry-After and tries
// again. Safe for every request here: the gateway rejects before forwarding, and writes
// carry an Idempotency-Key anyway.
export function withRateLimitRetry(send, maxRetries) {
  let res = send();
  for (let attempt = 0; res.status === 429 && attempt < (maxRetries === undefined ? MAX_RATE_LIMIT_RETRIES : maxRetries); attempt++) {
    rateLimited.add(1);
    sleep(retryAfterSeconds(res));
    res = send();
  }
  return res;
}

export function apiLogin(usernameOrEmail, journey) {
  return http.post(
    `${BASE_URL}/api/v1/users/login`,
    JSON.stringify({ usernameOrEmail, password: PASSWORD }),
    { headers: JSON_HEADERS, tags: { journey: journey || 'login' } },
  );
}

export function tokenOf(res) {
  try {
    return res.json('token');
  } catch (e) {
    return null;
  }
}

// Per-VU token cache (module state is per VU in k6). Access tokens are short lived, so a
// token is reused only for TOKEN_TTL_MS and is replaced on any 401.
const cache = {};

export function tokenFor(user, force) {
  const hit = cache[user.username] || (user.token ? { token: user.token, at: user.tokenAt } : undefined);
  if (!force && hit && Date.now() - hit.at < TOKEN_TTL_MS) {
    return hit.token;
  }
  const res = withRateLimitRetry(() => apiLogin(user.username, 'token'));
  const token = tokenOf(res);
  if (res.status !== 200 || !token) {
    fail(`re-login of ${user.username} returned ${res.status}`);
  }
  cache[user.username] = { token, at: Date.now() };
  return token;
}

// Runs send(token) with a valid token: retries once with a fresh login on 401 and
// waits out 429s.
export function authed(user, send) {
  let res = withRateLimitRetry(() => send(tokenFor(user)));
  if (res.status === 401) {
    res = withRateLimitRetry(() => send(tokenFor(user, true)));
  }
  return res;
}

// Creates one synthetic customer with two accounts so transfers stay inside the pool
// and the total balance is conserved. Paced to stay under the gateway's auth rate limit.
export function createSyntheticUser(runId, index) {
  const username = `load${runId}u${index}`;
  const email = `${username}@load.example.test`;
  const reg = withRateLimitRetry(() => http.post(
    `${BASE_URL}/api/v1/users/register`,
    JSON.stringify({ username, email, password: PASSWORD }),
    { headers: JSON_HEADERS, tags: { journey: 'setup' } },
  ));
  if (reg.status !== 201) {
    fail(`register ${username} returned ${reg.status}: ${reg.body}`);
  }
  sleep(SETUP_PAUSE_SECONDS);
  const user = { username, accounts: [] };
  const token = tokenFor(user, true);
  user.token = token;
  user.tokenAt = Date.now();
  for (const accountType of ['CHECKING', 'SAVINGS']) {
    const res = withRateLimitRetry(() => http.post(
      `${BASE_URL}/api/v1/accounts`,
      JSON.stringify({ accountType, initialBalance: INITIAL_BALANCE }),
      { headers: authHeaders(token), tags: { journey: 'setup' } },
    ));
    if (res.status !== 201) {
      fail(`create ${accountType} account for ${username} returned ${res.status}: ${res.body}`);
    }
    user.accounts.push(res.json('id'));
  }
  sleep(SETUP_PAUSE_SECONDS);
  return user;
}

// Reads the persisted balance of one account with a fresh token; null when the read failed.
export function balanceOf(user, accountId) {
  const res = authed(user, (token) => http.get(`${BASE_URL}/api/v1/accounts/${accountId}`, {
    headers: authHeaders(token),
    tags: { journey: 'verify' },
  }));
  if (res.status !== 200) {
    return null;
  }
  const value = Number(res.json('balance'));
  return Number.isNaN(value) ? null : value;
}
