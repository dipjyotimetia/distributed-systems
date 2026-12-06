import { NextRequest, NextResponse } from 'next/server';
import { writeSessionCookies } from '@/lib/auth/session';
import { withTraceparent } from '@/lib/api/trace-proxy';
import { clientForwardingHeaders } from '@/lib/api/forwarded';

export const runtime = 'nodejs';

const API_GATEWAY_URL = process.env.API_GATEWAY_URL || 'http://localhost:8080';

export async function POST(request: NextRequest) {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...clientForwardingHeaders(request),
  };
  const proxy = withTraceparent(request, headers, 'proxy users login');
  try {
    const body = await request.json();

    const response = await fetch(`${API_GATEWAY_URL}/api/v1/users/login`, {
      method: 'POST',
      headers,
      body: JSON.stringify(body),
    });

    const data = await response.json();
    proxy.end(response.status);

    if (response.ok) {
      // Neither token is ever returned to the browser: the access token goes into the
      // HttpOnly session cookie and the refresh token into its own path-scoped cookie.
      const {
        token,
        refreshToken,
        refreshExpiresIn,
        expiresIn: _expiresIn,
        ...profile
      } = data;
      void _expiresIn;
      if (typeof token !== 'string' || !token) {
        return NextResponse.json(
          { message: 'Missing session token' },
          { status: 502 },
        );
      }
      const session = NextResponse.json(profile, {
        headers: { 'Cache-Control': 'no-store' },
      });
      writeSessionCookies(session.cookies, request, {
        accessToken: token,
        refreshToken: typeof refreshToken === 'string' ? refreshToken : undefined,
        refreshExpiresIn:
          typeof refreshExpiresIn === 'number' ? refreshExpiresIn : undefined,
      });
      return session;
    }
    // Failed sign-in: pass the error through, minus anything that looks like a credential.
    const {
      token: _token,
      refreshToken: _refreshToken,
      accessToken: _accessToken,
      ...failure
    } = (data && typeof data === 'object' ? data : {}) as Record<string, unknown>;
    void _token;
    void _refreshToken;
    void _accessToken;
    return NextResponse.json(failure, {
      status: response.status,
      headers: { 'Cache-Control': 'no-store' },
    });
  } catch (error) {
    proxy.end(undefined, error);
    console.error('Login proxy error:', error);
    return NextResponse.json(
      { message: 'Internal server error' },
      { status: 500 },
    );
  }
}
