import http from 'k6/http';
import { fail } from 'k6';
import { BASE_URL, PASSWORD, INITIAL_BALANCE } from './config.js';

const JSON_HEADERS = { 'Content-Type': 'application/json' };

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

// Creates one synthetic customer with two accounts so transfers stay inside the
// pool and the total balance is conserved.
export function createSyntheticUser(runId, index) {
  const username = `load${runId}u${index}`;
  const email = `${username}@load.example.test`;
  const reg = http.post(
    `${BASE_URL}/api/v1/users/register`,
    JSON.stringify({ username, email, password: PASSWORD }),
    { headers: JSON_HEADERS, tags: { journey: 'setup' } },
  );
  if (reg.status !== 201) {
    fail(`register ${username} returned ${reg.status}: ${reg.body}`);
  }
  const loggedIn = apiLogin(username, 'setup');
  const token = tokenOf(loggedIn);
  if (loggedIn.status !== 200 || !token) {
    fail(`login ${username} returned ${loggedIn.status}`);
  }
  const accounts = ['CHECKING', 'SAVINGS'].map((accountType) => {
    const res = http.post(
      `${BASE_URL}/api/v1/accounts`,
      JSON.stringify({ accountType, initialBalance: INITIAL_BALANCE }),
      { headers: authHeaders(token), tags: { journey: 'setup' } },
    );
    if (res.status !== 201) {
      fail(`create ${accountType} account for ${username} returned ${res.status}: ${res.body}`);
    }
    return res.json('id');
  });
  return { username, token, accounts };
}

// Reads the persisted balance of one account; null when the read failed.
export function balanceOf(user, accountId) {
  const res = http.get(`${BASE_URL}/api/v1/accounts/${accountId}`, {
    headers: authHeaders(user.token),
    tags: { journey: 'verify' },
  });
  if (res.status !== 200) {
    return null;
  }
  const value = Number(res.json('balance'));
  return Number.isNaN(value) ? null : value;
}
