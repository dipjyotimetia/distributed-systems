import { NextRequest, NextResponse } from 'next/server';
import {
  clearSessionCookies,
  refreshCookieName,
  writeSessionCookies,
} from '@/lib/auth/session';
import {
  refreshSingleFlight,
  splitSessionBody,
  type RefreshOutcome,
} from '@/lib/auth/refresh-server';
import { withTraceparent } from '@/lib/api/trace-proxy';
import { clientForwardingHeaders } from '@/lib/api/forwarded';

export const runtime = 'nodejs';

const API_GATEWAY_URL = process.env.API_GATEWAY_URL || 'http://localhost:8080';
const noStore = { 'Cache-Control': 'no-store' };

/**
 * Exchanges the refresh cookie for a new access token and a rotated refresh token and sets
 * both cookies. This is the only route the refresh cookie is sent to, so the browser asks
 * it to renew the session when an API call comes back 401 (see refresh-client.ts).
 */
export async function POST(request: NextRequest) {
  const refreshToken = request.cookies.get(refreshCookieName)?.value;
  if (!refreshToken) {
    return NextResponse.json(
      { message: 'No refresh token' },
      { status: 401, headers: noStore },
    );
  }

  let outcome: RefreshOutcome;
  try {
    // Only the caller that actually runs the exchange opens (and ends) a trace span.
    outcome = await refreshSingleFlight(refreshToken, async (token) => {
      const headers: Record<string, string> = {
        'Content-Type': 'application/json',
        ...clientForwardingHeaders(request),
      };
      const proxy = withTraceparent(request, headers, 'proxy users refresh');
      try {
        const response = await fetch(`${API_GATEWAY_URL}/api/v1/users/refresh`, {
          method: 'POST',
          headers,
          body: JSON.stringify({ refreshToken: token }),
          cache: 'no-store',
          signal: AbortSignal.timeout(10000),
        });
        proxy.end(response.status);
        // Only a 401 says the token is definitely dead. Anything else (400, 429, 5xx) leaves
        // the cookies alone: the session may still be good and the next attempt can succeed.
        if (response.status === 401) {
          return { kind: 'rejected' };
        }
        if (!response.ok) {
          return {
            kind: 'unavailable',
            status: response.status,
            retryAfter: response.headers.get('retry-after') ?? undefined,
          };
        }
        const session = splitSessionBody(await response.json());
        return session ?? { kind: 'unavailable', status: 502 };
      } catch (error) {
        proxy.end(undefined, error);
        throw error;
      }
    });
  } catch (error) {
    console.error('Refresh proxy error:', error);
    return NextResponse.json(
      { message: 'Internal server error' },
      { status: 502, headers: noStore },
    );
  }

  if (outcome.kind === 'ok') {
    const response = NextResponse.json(outcome.profile, { headers: noStore });
    writeSessionCookies(response.cookies, request, outcome);
    return response;
  }
  if (outcome.kind === 'rejected') {
    // Unknown, expired, revoked or replayed: drop both cookies so the app signs in again.
    const response = NextResponse.json(
      { message: 'Session expired' },
      { status: 401, headers: noStore },
    );
    clearSessionCookies(response.cookies, request);
    return response;
  }
  // Rate limited or the backend is down: keep the cookies, the session may still be good.
  return NextResponse.json(
    { message: 'Unable to refresh session' },
    {
      status: outcome.status === 429 ? 429 : 502,
      headers: outcome.retryAfter
        ? { ...noStore, 'Retry-After': outcome.retryAfter }
        : noStore,
    },
  );
}

/** Logout: revokes the refresh token family upstream (best effort) and clears both cookies. */
export async function DELETE(request: NextRequest) {
  const refreshToken = request.cookies.get(refreshCookieName)?.value;
  if (refreshToken) {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      ...clientForwardingHeaders(request),
    };
    const proxy = withTraceparent(request, headers, 'proxy users logout');
    try {
      const response = await fetch(`${API_GATEWAY_URL}/api/v1/users/logout`, {
        method: 'POST',
        headers,
        body: JSON.stringify({ refreshToken }),
        cache: 'no-store',
        signal: AbortSignal.timeout(5000),
      });
      proxy.end(response.status);
    } catch (error) {
      // The cookies are cleared regardless; the token still expires on its own.
      proxy.end(undefined, error);
      console.error('Logout revoke error:', error);
    }
  }
  const response = new NextResponse(null, { status: 204, headers: noStore });
  clearSessionCookies(response.cookies, request);
  return response;
}
