/** @jest-environment node */

import { NextRequest } from 'next/server';
import { proxy } from '@/proxy';
import {
  contentSecurityPolicy,
  HSTS_VALUE,
  isHttps,
  securityHeaders,
} from '../headers';
import nextConfig from '../../../../next.config';

describe('content security policy', () => {
  const directives = (csp: string) =>
    Object.fromEntries(csp.split('; ').map((part) => [part.split(' ')[0], part]));

  it('forbids framing, plugins and foreign origins', () => {
    const csp = directives(contentSecurityPolicy());
    expect(csp['default-src']).toBe("default-src 'self'");
    expect(csp['frame-ancestors']).toBe("frame-ancestors 'none'");
    expect(csp['object-src']).toBe("object-src 'none'");
    expect(csp['base-uri']).toBe("base-uri 'self'");
    expect(csp['form-action']).toBe("form-action 'self'");
    expect(csp['connect-src']).toBe("connect-src 'self'");
  });

  it('allows eval only in development', () => {
    expect(contentSecurityPolicy(false)).not.toContain("'unsafe-eval'");
    expect(contentSecurityPolicy(true)).toContain("'unsafe-eval'");
  });

  it('never lists a wildcard source', () => {
    expect(contentSecurityPolicy(true)).not.toMatch(/(^|\s)\*(\s|;|$)/);
  });
});

describe('static security headers', () => {
  it('include the CSP, nosniff, framing and referrer rules', () => {
    const headers = Object.fromEntries(securityHeaders().map((h) => [h.key, h.value]));
    expect(headers['Content-Security-Policy']).toContain("frame-ancestors 'none'");
    expect(headers['X-Content-Type-Options']).toBe('nosniff');
    expect(headers['X-Frame-Options']).toBe('DENY');
    expect(headers['Referrer-Policy']).toBe('strict-origin-when-cross-origin');
    expect(headers['Permissions-Policy']).toContain('camera=()');
  });

  it('are applied to every route by next.config', async () => {
    const rules = await nextConfig.headers!();
    expect(rules).toHaveLength(1);
    expect(rules[0].source).toBe('/:path*');
    expect(rules[0].headers.map((h) => h.key)).toContain('Content-Security-Policy');
  });
});

describe('HSTS', () => {
  const request = (url: string, headers: HeadersInit = {}) => new NextRequest(url, { headers });

  it('is sent over https and behind a TLS-terminating proxy, not over plain http', () => {
    expect(isHttps(request('https://bank.example/'))).toBe(true);
    expect(isHttps(request('http://bank.example/', { 'x-forwarded-proto': 'https' }))).toBe(true);
    expect(isHttps(request('http://bank.example/', { 'x-forwarded-proto': 'https, http' }))).toBe(true);
    expect(isHttps(request('http://bank.example/'))).toBe(false);
    expect(isHttps(request('http://bank.example/', { 'x-forwarded-proto': 'http' }))).toBe(false);
  });

  it('is added by the proxy to pages and API responses', () => {
    jest.spyOn(console, 'log').mockImplementation(() => undefined);
    const page = proxy(request('http://bank.example/dashboard', { 'x-forwarded-proto': 'https' }));
    expect(page.headers.get('strict-transport-security')).toBe(HSTS_VALUE);
    const api = proxy(request('https://bank.example/api/v1/accounts'));
    expect(api.headers.get('strict-transport-security')).toBe(HSTS_VALUE);
    expect(proxy(request('http://bank.example/dashboard')).headers.get('strict-transport-security')).toBeNull();
  });

  it('only turns the session cookie into an Authorization header for API routes', () => {
    jest.spyOn(console, 'log').mockImplementation(() => undefined);
    const cookie = { cookie: 'auth_token=abc' };
    const api = proxy(request('http://bank.example/api/v1/accounts', cookie));
    expect(api.headers.get('x-middleware-request-authorization')).toBe('Bearer abc');
    const page = proxy(request('http://bank.example/dashboard', cookie));
    expect(page.headers.get('x-middleware-request-authorization')).toBeNull();
  });
});
