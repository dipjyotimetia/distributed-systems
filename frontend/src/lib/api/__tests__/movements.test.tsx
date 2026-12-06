import { act, renderHook } from '@testing-library/react';
import { apiFetch } from '@/lib/api/fetch';
import {
  MOVEMENT_RETRY_DELAY_MS,
  SESSION_ENDED_MESSAGE,
  useMovement,
} from '@/lib/api/movements';
import type { MovementIntent } from '@/gen/openapi/transactions/src';

jest.mock('@/lib/api/fetch', () => ({ apiFetch: jest.fn() }));
const auth = { user: { id: 5 } };
jest.mock('@/lib/auth/context', () => ({ useAuth: () => auth }));

const fetchMock = jest.mocked(apiFetch);
const traceId = '4bf92f3577b34da6a3ce929d0e0e4736';
const intent: MovementIntent = {
  type: 'DEPOSIT',
  toAccountId: 61,
  money: { currency: 'USD', amount: '25.00' },
};
const storageKey = 'banking.movement.5.DEPOSIT.61';

function reply(status: number, body: unknown = {}, headers: Record<string, string> = {}) {
  const lower = Object.fromEntries(Object.entries(headers).map(([k, v]) => [k.toLowerCase(), v]));
  return {
    status,
    ok: status >= 200 && status < 300,
    headers: { get: (name: string) => lower[name.toLowerCase()] ?? null },
    json: async () => body,
    text: async () => JSON.stringify(body),
  } as unknown as Response;
}

const outcome = (status: 'PENDING' | 'POSTED' | 'REJECTED', reasonCode?: string) => ({
  id: '0d6f8a50-6b35-4c7c-9a65-4c4b0c0b5a11',
  status,
  reasonCode,
  createdAt: '2026-12-01T00:00:00Z',
  updatedAt: '2026-12-01T00:00:00Z',
});

function headerOf(call: number, name: string) {
  const init = fetchMock.mock.calls[call][1] as RequestInit;
  return new Headers(init.headers).get(name);
}

async function flush(ms = 0) {
  await act(async () => {
    await jest.advanceTimersByTimeAsync(ms);
  });
}

async function mount() {
  const hook = renderHook(() => useMovement('DEPOSIT', '61'));
  await flush();
  expect(hook.result.current.ready).toBe(true);
  return hook;
}

// jest.setup.js stubs sessionStorage with no-op mocks; these tests need it to keep values.
function memoryStorage(): Storage {
  const items = new Map<string, string>();
  return {
    get length() {
      return items.size;
    },
    key: (index: number) => [...items.keys()][index] ?? null,
    getItem: (key: string) => items.get(key) ?? null,
    setItem: (key: string, value: string) => void items.set(key, String(value)),
    removeItem: (key: string) => void items.delete(key),
    clear: () => items.clear(),
  };
}

let uuid = 0;
beforeEach(() => {
  jest.useFakeTimers({ doNotFake: ['queueMicrotask'] });
  fetchMock.mockReset();
  Object.defineProperty(window, 'sessionStorage', {
    value: memoryStorage(),
    writable: true,
    configurable: true,
  });
  uuid = 0;
  Object.defineProperty(globalThis.crypto, 'randomUUID', {
    configurable: true,
    value: () => `00000000-0000-4000-8000-00000000000${++uuid}`,
  });
});
afterEach(() => {
  jest.useRealTimers();
});

it('sends the movement through the refreshing fetch with one key that survives retries and reloads', async () => {
  fetchMock.mockResolvedValueOnce(reply(503)).mockResolvedValueOnce(reply(503));
  const first = await mount();
  act(() => first.result.current.submit(intent));
  await flush();

  expect(fetchMock).toHaveBeenCalledTimes(1);
  expect(fetchMock.mock.calls[0][0]).toBe('/api/v1/movements');
  const key = headerOf(0, 'idempotency-key');
  expect(key).toBe('00000000-0000-4000-8000-000000000001');
  expect(JSON.parse(sessionStorage.getItem(storageKey)!).key).toBe(key);
  expect(first.result.current.failure).toMatch(/temporarily unavailable/);

  await flush(MOVEMENT_RETRY_DELAY_MS);
  expect(fetchMock).toHaveBeenCalledTimes(2);
  expect(headerOf(1, 'idempotency-key')).toBe(key);
  first.unmount();

  // A reload picks the saved attempt back up and replays it with the same key.
  fetchMock.mockResolvedValueOnce(reply(201, outcome('POSTED'), { 'x-trace-id': traceId }));
  const second = await mount();
  await flush();
  expect(fetchMock).toHaveBeenCalledTimes(3);
  expect(headerOf(2, 'idempotency-key')).toBe(key);
  expect(second.result.current.submission?.outcome?.status).toBe('POSTED');
  expect(second.result.current.submission?.traceId).toBe(traceId);
  expect(second.result.current.failure).toBe('');
});

it('polls a PENDING movement until it settles', async () => {
  fetchMock
    .mockResolvedValueOnce(reply(202, outcome('PENDING', 'LEDGER_UNRESOLVED'), { 'x-trace-id': traceId }))
    .mockResolvedValueOnce(reply(200, outcome('PENDING', 'LEDGER_UNRESOLVED')))
    .mockResolvedValueOnce(reply(200, outcome('POSTED')));
  const { result } = await mount();
  act(() => result.current.submit(intent));
  await flush();
  expect(result.current.submission?.outcome?.status).toBe('PENDING');
  expect(result.current.submission?.traceId).toBe(traceId);

  await flush(MOVEMENT_RETRY_DELAY_MS);
  expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/movements/0d6f8a50-6b35-4c7c-9a65-4c4b0c0b5a11');
  expect(result.current.submission?.outcome?.status).toBe('PENDING');

  await flush(MOVEMENT_RETRY_DELAY_MS);
  expect(result.current.submission?.outcome?.status).toBe('POSTED');
  await flush(MOVEMENT_RETRY_DELAY_MS * 3);
  expect(fetchMock).toHaveBeenCalledTimes(3);
});

it('stops on a key conflict and keeps the saved attempt', async () => {
  fetchMock.mockResolvedValueOnce(reply(409, { code: 'IDEMPOTENCY_CONFLICT' }));
  const { result } = await mount();
  act(() => result.current.submit(intent));
  await flush();
  expect(result.current.failure).toMatch(/conflicts with a previous movement/);
  await flush(MOVEMENT_RETRY_DELAY_MS * 3);
  expect(fetchMock).toHaveBeenCalledTimes(1);
  expect(sessionStorage.getItem(storageKey)).not.toBeNull();
});

it('treats a 401 after the refresh failed as signed out and stops polling', async () => {
  fetchMock
    .mockResolvedValueOnce(reply(202, outcome('PENDING')))
    .mockResolvedValueOnce(reply(401, { code: 'UNAUTHENTICATED' }));
  const { result } = await mount();
  act(() => result.current.submit(intent));
  await flush();
  await flush(MOVEMENT_RETRY_DELAY_MS);

  expect(result.current.signedOut).toBe(true);
  expect(result.current.failure).toBe(SESSION_ENDED_MESSAGE);
  await flush(MOVEMENT_RETRY_DELAY_MS * 5);
  expect(fetchMock).toHaveBeenCalledTimes(2);
  // The attempt is kept so signing in again resumes it instead of submitting a new one.
  expect(JSON.parse(sessionStorage.getItem(storageKey)!).outcome.status).toBe('PENDING');
});

it('forgets an attempt the server refused as invalid', async () => {
  fetchMock.mockResolvedValueOnce(reply(422, { code: 'INVALID_INPUT' }));
  const { result } = await mount();
  act(() => result.current.submit(intent));
  await flush();
  expect(result.current.submission).toBeUndefined();
  expect(result.current.failure).toMatch(/could not be accepted/);
  expect(sessionStorage.getItem(storageKey)).toBeNull();
});
