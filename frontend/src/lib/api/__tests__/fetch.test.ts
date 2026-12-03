import { apiFetch } from '../fetch';
import { resetRefreshState } from '../../auth/refresh-client';

const reply = (status: number) => ({ ok: status < 400, status }) as Response;

let fetchMock: jest.Mock;

beforeEach(() => {
  resetRefreshState();
  fetchMock = jest.fn();
  globalThis.fetch = fetchMock as unknown as typeof fetch;
});

describe('apiFetch', () => {
  it('passes a successful response straight through', async () => {
    fetchMock.mockResolvedValueOnce(reply(200));
    const response = await apiFetch('/api/v1/cards');
    expect(response.status).toBe(200);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('does not touch other error statuses', async () => {
    fetchMock.mockResolvedValueOnce(reply(403));
    expect((await apiFetch('/api/v1/cards')).status).toBe(403);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('renews the session on 401 and replays the same request once', async () => {
    fetchMock
      .mockResolvedValueOnce(reply(401)) // original
      .mockResolvedValueOnce(reply(200)) // POST /refresh
      .mockResolvedValueOnce(reply(200)); // replay
    const init = { method: 'POST', body: '{"a":1}' };

    const response = await apiFetch('/api/v1/kyc', init);

    expect(response.status).toBe(200);
    expect(fetchMock.mock.calls.map((call) => call[0])).toEqual([
      '/api/v1/kyc',
      '/api/v1/users/refresh',
      '/api/v1/kyc',
    ]);
    expect(fetchMock.mock.calls[2][1]).toBe(init);
  });

  it('returns the original 401 and leaves the page alone when the refresh is unavailable', async () => {
    fetchMock.mockResolvedValueOnce(reply(401)).mockResolvedValueOnce(reply(503));
    const response = await apiFetch('/api/v1/cards');
    expect(response.status).toBe(401);
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('returns the original 401 when the refresh cannot be reached at all', async () => {
    fetchMock.mockResolvedValueOnce(reply(401)).mockRejectedValueOnce(new Error('offline'));
    expect((await apiFetch('/api/v1/cards')).status).toBe(401);
  });

  it('gives up with the 401 when the refresh token is rejected', async () => {
    fetchMock.mockResolvedValueOnce(reply(401)).mockResolvedValueOnce(reply(401));
    const response = await apiFetch('/api/v1/cards');
    expect(response.status).toBe(401);
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('shares one refresh between concurrent 401s', async () => {
    fetchMock.mockImplementation(async (url: string) => {
      if (url === '/api/v1/users/refresh') return reply(200);
      return fetchMock.mock.calls.filter((call) => call[0] === url).length <= 1 ? reply(401) : reply(200);
    });
    const responses = await Promise.all([apiFetch('/api/v1/cards'), apiFetch('/api/v1/kyc')]);
    expect(responses.map((response) => response.status)).toEqual([200, 200]);
    expect(fetchMock.mock.calls.filter((call) => call[0] === '/api/v1/users/refresh')).toHaveLength(1);
  });

  it('never refreshes for the credential endpoints', async () => {
    fetchMock.mockResolvedValueOnce(reply(401));
    expect((await apiFetch('/api/v1/users/login', { method: 'POST' })).status).toBe(401);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });
});
