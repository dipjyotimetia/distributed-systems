/** @jest-environment node */

import { NextRequest } from 'next/server';
import { POST as login } from '@/app/api/v1/users/login/route';
import { POST as logout } from '@/app/api/v1/users/logout/route';
import {
  POST as refresh,
  DELETE as revoke,
} from '@/app/api/v1/users/refresh/route';
import { resetRefreshSingleFlight } from '@/lib/auth/refresh-server';
import {
  refreshCookieName,
  refreshCookiePath,
  sessionCookieName,
} from '@/lib/auth/session';

const sessionBody = (suffix: string) => ({
  token: `access-${suffix}`,
  type: 'Bearer',
  expiresIn: 900,
  refreshToken: `refresh-${suffix}`,
  refreshExpiresIn: 604800,
  id: 7,
  username: 'alice',
  email: 'alice@example.com',
  roles: ['USER'],
});

const jsonResponse = (body: unknown, status = 200, headers: HeadersInit = {}) =>
  Response.json(body, { status, headers });

function setCookies(response: Response): Record<string, string> {
  const byName: Record<string, string> = {};
  for (const line of response.headers.getSetCookie()) {
    byName[line.split('=')[0]] = line;
  }
  return byName;
}

function request(path: string, init: { cookie?: string; headers?: HeadersInit; method?: string; body?: string } = {}) {
  const headers = new Headers(init.headers);
  if (init.cookie) headers.set('cookie', init.cookie);
  return new NextRequest(`http://localhost:3000${path}`, {
    method: init.method ?? 'POST',
    headers,
    body: init.body,
  });
}

beforeEach(() => resetRefreshSingleFlight());
afterEach(() => jest.restoreAllMocks());

describe('login', () => {
  it('keeps both tokens out of the body and puts them in separate cookies', async () => {
    jest.spyOn(globalThis, 'fetch').mockResolvedValue(jsonResponse(sessionBody('1')));
    const response = await login(
      request('/api/v1/users/login', {
        headers: { 'x-forwarded-for': '203.0.113.9' },
        body: JSON.stringify({ usernameOrEmail: 'alice', password: 'Password123' }),
      }),
    );

    const body = await response.json();
    expect(body).toEqual({ type: 'Bearer', id: 7, username: 'alice', email: 'alice@example.com', roles: ['USER'] });

    const cookies = setCookies(response);
    expect(cookies[sessionCookieName]).toMatch(/access-1/);
    expect(cookies[sessionCookieName]).toMatch(/HttpOnly/i);
    expect(cookies[sessionCookieName]).toMatch(/SameSite=lax/i);
    expect(cookies[sessionCookieName]).toMatch(/Path=\/(;|$)/);

    const refreshCookie = cookies[refreshCookieName];
    expect(refreshCookie).toMatch(/refresh-1/);
    expect(refreshCookie).toMatch(/HttpOnly/i);
    expect(refreshCookie).toMatch(/SameSite=strict/i);
    expect(refreshCookie).toContain(`Path=${refreshCookiePath}`);
    expect(refreshCookie).toMatch(/Max-Age=604800/i);
    expect(refreshCookie).not.toMatch(/Secure/i);
  });

  it('never returns tokens in the body, whatever headers the caller sends', async () => {
    jest.spyOn(globalThis, 'fetch').mockResolvedValue(jsonResponse(sessionBody('1')));
    const response = await login(request('/api/v1/users/login', { body: '{}' }));
    const body = await response.json();
    expect(body).not.toHaveProperty('token');
    expect(body).not.toHaveProperty('refreshToken');
    expect(JSON.stringify(body)).not.toMatch(/access-1|refresh-1/);
    expect(setCookies(response)[sessionCookieName]).toMatch(/HttpOnly/i);
  });

  describe('client address for the gateway rate limit', () => {
    const original = process.env.TRUSTED_INGRESS_HOPS;
    afterEach(() => {
      if (original === undefined) delete process.env.TRUSTED_INGRESS_HOPS;
      else process.env.TRUSTED_INGRESS_HOPS = original;
    });

    async function forwardedFor(header: string | undefined) {
      const upstream = jest.spyOn(globalThis, 'fetch').mockResolvedValue(jsonResponse(sessionBody('1')));
      await login(
        request('/api/v1/users/login', {
          headers: header ? { 'x-forwarded-for': header } : {},
          body: '{}',
        }),
      );
      return new Headers(upstream.mock.calls[0][1]?.headers).get('x-forwarded-for');
    }

    it('ignores a client-supplied X-Forwarded-For by default', async () => {
      delete process.env.TRUSTED_INGRESS_HOPS;
      expect(await forwardedFor('6.6.6.6')).toBeNull();
    });

    it('sends only the entry the trusted ingress appended, never what the client prepended', async () => {
      process.env.TRUSTED_INGRESS_HOPS = '1';
      expect(await forwardedFor('6.6.6.6, 203.0.113.9')).toBe('203.0.113.9');
    });

    it('counts hops from the right and drops values that are not IP addresses', async () => {
      process.env.TRUSTED_INGRESS_HOPS = '2';
      expect(await forwardedFor('6.6.6.6, 203.0.113.9, 10.0.0.1')).toBe('203.0.113.9');
      jest.restoreAllMocks();
      process.env.TRUSTED_INGRESS_HOPS = '1';
      expect(await forwardedFor('203.0.113.9, not-an-ip')).toBeNull();
    });
  });

  it('marks the refresh cookie Secure behind HTTPS', async () => {
    jest.spyOn(globalThis, 'fetch').mockResolvedValue(jsonResponse(sessionBody('1')));
    const response = await login(
      request('/api/v1/users/login', {
        headers: { 'x-forwarded-proto': 'https' },
        body: '{}',
      }),
    );
    expect(setCookies(response)[refreshCookieName]).toMatch(/Secure/i);
  });

  it('does not set cookies when the credentials are rejected', async () => {
    jest.spyOn(globalThis, 'fetch').mockResolvedValue(jsonResponse({ message: 'Invalid credentials' }, 401));
    const response = await login(
      request('/api/v1/users/login', { body: '{}' }),
    );
    expect(response.status).toBe(401);
    expect(response.headers.getSetCookie()).toEqual([]);
  });
});

describe('refresh', () => {
  const cookie = `${refreshCookieName}=refresh-1`;

  it('rotates the refresh token and renews both cookies', async () => {
    const upstream = jest.spyOn(globalThis, 'fetch').mockResolvedValue(jsonResponse(sessionBody('2')));
    const response = await refresh(request(refreshCookiePath, { cookie }));

    expect(response.status).toBe(200);
    expect(await response.json()).not.toHaveProperty('token');
    const cookies = setCookies(response);
    expect(cookies[sessionCookieName]).toMatch(/access-2/);
    expect(cookies[refreshCookieName]).toMatch(/refresh-2/);
    expect(cookies[refreshCookieName]).toMatch(/SameSite=strict/i);

    expect(upstream.mock.calls[0][0]).toBe('http://localhost:8080/api/v1/users/refresh');
    expect(JSON.parse(String(upstream.mock.calls[0][1]?.body))).toEqual({ refreshToken: 'refresh-1' });
  });

  it('answers 401 without calling the gateway when there is no refresh cookie', async () => {
    const upstream = jest.spyOn(globalThis, 'fetch');
    const response = await refresh(request(refreshCookiePath));
    expect(response.status).toBe(401);
    expect(upstream).not.toHaveBeenCalled();
  });

  it('shares one exchange between concurrent requests with the same token', async () => {
    let release: (value: Response) => void = () => undefined;
    const upstream = jest.spyOn(globalThis, 'fetch').mockImplementation(
      () => new Promise<Response>((resolve) => { release = resolve; }),
    );

    const first = refresh(request(refreshCookiePath, { cookie }));
    const second = refresh(request(refreshCookiePath, { cookie }));
    await new Promise((resolve) => setImmediate(resolve));
    release(jsonResponse(sessionBody('2')));
    const [a, b] = await Promise.all([first, second]);

    expect(upstream).toHaveBeenCalledTimes(1);
    expect(a.status).toBe(200);
    expect(b.status).toBe(200);
    expect(setCookies(a)[refreshCookieName]).toMatch(/refresh-2/);
    expect(setCookies(b)[refreshCookieName]).toMatch(/refresh-2/);
  });

  it('does not cache a finished exchange: a late duplicate goes upstream, where the grace window lives', async () => {
    const upstream = jest.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(jsonResponse(sessionBody('2')))
      .mockResolvedValueOnce(jsonResponse(sessionBody('3')));
    await refresh(request(refreshCookiePath, { cookie }));
    const late = await refresh(request(refreshCookiePath, { cookie }));
    expect(late.status).toBe(200);
    expect(upstream).toHaveBeenCalledTimes(2);
    expect(setCookies(late)[refreshCookieName]).toMatch(/refresh-3/);
  });

  it.each([400, 403, 500])('keeps the cookies when the gateway answers %i', async (status) => {
    jest.spyOn(globalThis, 'fetch').mockResolvedValue(jsonResponse({}, status));
    const response = await refresh(request(refreshCookiePath, { cookie }));
    expect(response.status).toBe(502);
    expect(response.headers.getSetCookie()).toEqual([]);
  });

  it('clears both cookies when the token is rejected (expired, revoked or replayed)', async () => {
    jest.spyOn(globalThis, 'fetch').mockResolvedValue(jsonResponse({ message: 'Invalid refresh token' }, 401));
    const response = await refresh(request(refreshCookiePath, { cookie }));

    expect(response.status).toBe(401);
    const cookies = setCookies(response);
    expect(cookies[sessionCookieName]).toMatch(/Max-Age=0/i);
    expect(cookies[refreshCookieName]).toMatch(/Max-Age=0/i);
    expect(cookies[refreshCookieName]).toContain(`Path=${refreshCookiePath}`);
  });

  it('keeps the session when the backend is unavailable or rate limited', async () => {
    const upstream = jest.spyOn(globalThis, 'fetch');
    upstream.mockResolvedValueOnce(jsonResponse({}, 503));
    const down = await refresh(request(refreshCookiePath, { cookie }));
    expect(down.status).toBe(502);
    expect(down.headers.getSetCookie()).toEqual([]);

    upstream.mockResolvedValueOnce(jsonResponse({}, 429, { 'retry-after': '3' }));
    const limited = await refresh(request(refreshCookiePath, { cookie }));
    expect(limited.status).toBe(429);
    expect(limited.headers.get('retry-after')).toBe('3');
    expect(limited.headers.getSetCookie()).toEqual([]);
  });

  it('answers 502 when the gateway cannot be reached', async () => {
    jest.spyOn(globalThis, 'fetch').mockRejectedValue(new Error('offline'));
    jest.spyOn(console, 'error').mockImplementation(() => undefined);
    const response = await refresh(request(refreshCookiePath, { cookie }));
    expect(response.status).toBe(502);
  });
});

describe('logout', () => {
  it('revokes the refresh token upstream and clears both cookies', async () => {
    const upstream = jest.spyOn(globalThis, 'fetch').mockResolvedValue(new Response(null, { status: 204 }));
    const response = await revoke(
      request(refreshCookiePath, { method: 'DELETE', cookie: `${refreshCookieName}=refresh-9` }),
    );

    expect(response.status).toBe(204);
    expect(upstream.mock.calls[0][0]).toBe('http://localhost:8080/api/v1/users/logout');
    expect(JSON.parse(String(upstream.mock.calls[0][1]?.body))).toEqual({ refreshToken: 'refresh-9' });
    const cookies = setCookies(response);
    expect(cookies[sessionCookieName]).toMatch(/Max-Age=0/i);
    expect(cookies[refreshCookieName]).toMatch(/Max-Age=0/i);
  });

  it('still clears the cookies when the revocation call fails', async () => {
    jest.spyOn(globalThis, 'fetch').mockRejectedValue(new Error('offline'));
    jest.spyOn(console, 'error').mockImplementation(() => undefined);
    const response = await revoke(
      request(refreshCookiePath, { method: 'DELETE', cookie: `${refreshCookieName}=refresh-9` }),
    );
    expect(response.status).toBe(204);
    expect(setCookies(response)[refreshCookieName]).toMatch(/Max-Age=0/i);
  });

  it('the plain logout route clears both cookies too', () => {
    const response = logout(request('/api/v1/users/logout'));
    const cookies = setCookies(response);
    expect(cookies[sessionCookieName]).toMatch(/Max-Age=0/i);
    expect(cookies[refreshCookieName]).toMatch(/Max-Age=0/i);
    expect(cookies[refreshCookieName]).toContain(`Path=${refreshCookiePath}`);
  });
});
