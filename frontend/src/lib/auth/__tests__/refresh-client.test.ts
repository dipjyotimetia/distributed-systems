import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import {
  endSession,
  installRefreshInterceptor,
  refreshSession,
  resetRefreshState,
} from '../refresh-client';

// jest.setup.js replaces axios with a stub; these tests need the real client and interceptors.
const { default: axios, AxiosError } = jest.requireActual<typeof import('axios')>('axios');

const okResponse = (config: InternalAxiosRequestConfig, data: unknown = {}) => ({
  data,
  status: 200,
  statusText: 'OK',
  headers: {},
  config,
});

function unauthorized(config: InternalAxiosRequestConfig) {
  return new AxiosError('Unauthorized', 'ERR_BAD_REQUEST', config, null, {
    data: {},
    status: 401,
    statusText: 'Unauthorized',
    headers: {},
    config,
  });
}

/** An axios instance whose backend answers 401 until `allow()` is called. */
function fakeApi() {
  let authorized = false;
  const calls: string[] = [];
  const adapter: AxiosAdapter = async (config) => {
    calls.push(config.url ?? '');
    if (authorized || config.url === '/api/v1/users/login') {
      return okResponse(config, { url: config.url });
    }
    throw unauthorized(config);
  };
  const instance = axios.create({ adapter });
  return { instance, calls, allow: () => { authorized = true; } };
}

let fetchMock: jest.Mock;

beforeEach(() => {
  resetRefreshState();
  fetchMock = jest.fn();
  globalThis.fetch = fetchMock as unknown as typeof fetch;
});

describe('refreshSession', () => {
  it('posts to the refresh route with cookies and reports success', async () => {
    fetchMock.mockResolvedValue({ ok: true, status: 200 });
    await expect(refreshSession()).resolves.toBe('renewed');
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/users/refresh',
      expect.objectContaining({ method: 'POST', credentials: 'same-origin' }),
    );
  });

  it('is single flight: concurrent callers share one request', async () => {
    let finish: (value: { ok: boolean; status: number }) => void = () => undefined;
    fetchMock.mockImplementation(() => new Promise((resolve) => { finish = resolve; }));

    const results = [refreshSession(), refreshSession(), refreshSession()];
    finish({ ok: true, status: 200 });

    await expect(Promise.all(results)).resolves.toEqual(['renewed', 'renewed', 'renewed']);
    expect(fetchMock).toHaveBeenCalledTimes(1);

    // The next refresh, after the first settled, is a new request.
    fetchMock.mockResolvedValue({ ok: false, status: 401 });
    await expect(refreshSession()).resolves.toBe('rejected');
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('tells a rejected token (401) apart from an unavailable service', async () => {
    fetchMock.mockResolvedValueOnce({ ok: false, status: 401 });
    await expect(refreshSession()).resolves.toBe('rejected');
    for (const status of [429, 500, 502, 503]) {
      fetchMock.mockResolvedValueOnce({ ok: false, status });
      await expect(refreshSession()).resolves.toBe('unavailable');
    }
  });

  it('treats a network failure as unavailable, not as a lost session', async () => {
    fetchMock.mockRejectedValue(new Error('offline'));
    await expect(refreshSession()).resolves.toBe('unavailable');
  });
});

describe('installRefreshInterceptor', () => {
  it('renews the session on 401 and replays the request once', async () => {
    const api = fakeApi();
    installRefreshInterceptor(api.instance);
    fetchMock.mockImplementation(async () => {
      api.allow();
      return { ok: true, status: 200 };
    });

    const response = await api.instance.get('/api/v1/accounts');

    expect(response.data).toEqual({ url: '/api/v1/accounts' });
    expect(api.calls).toEqual(['/api/v1/accounts', '/api/v1/accounts']);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('several 401s at once trigger a single refresh', async () => {
    const api = fakeApi();
    installRefreshInterceptor(api.instance);
    fetchMock.mockImplementation(async () => {
      await new Promise((resolve) => setTimeout(resolve, 5));
      api.allow();
      return { ok: true, status: 200 };
    });

    const responses = await Promise.all([
      api.instance.get('/api/v1/accounts'),
      api.instance.get('/api/v1/transactions'),
      api.instance.get('/api/v1/users/profile'),
    ]);

    expect(responses).toHaveLength(3);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('gives up and reports the lost session when the refresh token is rejected', async () => {
    const api = fakeApi();
    const lost = jest.fn();
    installRefreshInterceptor(api.instance, lost);
    fetchMock.mockResolvedValue({ ok: false, status: 401 });

    await expect(api.instance.get('/api/v1/accounts')).rejects.toMatchObject({
      response: { status: 401 },
    });
    expect(lost).toHaveBeenCalledTimes(1);
    expect(api.calls).toEqual(['/api/v1/accounts']);
  });

  it('does not report a lost session when the refresh is merely unavailable', async () => {
    const api = fakeApi();
    const lost = jest.fn();
    installRefreshInterceptor(api.instance, lost);
    fetchMock.mockResolvedValue({ ok: false, status: 503 });

    await expect(api.instance.get('/api/v1/accounts')).rejects.toMatchObject({
      response: { status: 401 },
    });
    expect(lost).not.toHaveBeenCalled();

    fetchMock.mockRejectedValue(new Error('offline'));
    await expect(api.instance.get('/api/v1/transactions')).rejects.toBeDefined();
    expect(lost).not.toHaveBeenCalled();
  });

  it('does not loop when the replayed request is rejected again', async () => {
    const api = fakeApi();
    installRefreshInterceptor(api.instance);
    fetchMock.mockResolvedValue({ ok: true, status: 200 }); // refresh "succeeds" but the API still says 401

    await expect(api.instance.get('/api/v1/accounts')).rejects.toMatchObject({
      response: { status: 401 },
    });
    expect(api.calls).toEqual(['/api/v1/accounts', '/api/v1/accounts']);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('never refreshes for credential or refresh endpoints', async () => {
    const instance = axios.create({
      adapter: async (config) => {
        throw unauthorized(config);
      },
    });
    installRefreshInterceptor(instance);

    await expect(instance.post('/api/v1/users/login', {})).rejects.toBeDefined();
    await expect(instance.post('/api/v1/users/refresh')).rejects.toBeDefined();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('leaves other errors alone', async () => {
    const instance = axios.create({
      adapter: async (config) => {
        throw new AxiosError('Forbidden', 'ERR_BAD_REQUEST', config, null, {
          data: {}, status: 403, statusText: 'Forbidden', headers: {}, config,
        });
      },
    });
    installRefreshInterceptor(instance);

    await expect(instance.get('/api/v1/accounts')).rejects.toMatchObject({ response: { status: 403 } });
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

describe('endSession', () => {
  it('asks the server to revoke the refresh token and clear the cookies', async () => {
    fetchMock.mockResolvedValue({ ok: true });
    await endSession();
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/users/refresh',
      expect.objectContaining({ method: 'DELETE', credentials: 'same-origin' }),
    );
  });

  it('does not throw when the request fails', async () => {
    fetchMock.mockRejectedValue(new Error('offline'));
    await expect(endSession()).resolves.toBeUndefined();
  });
});
