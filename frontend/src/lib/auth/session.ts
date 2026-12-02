import { NextRequest } from 'next/server';

export const sessionCookieName =
  process.env.NEXT_PUBLIC_JWT_COOKIE_NAME || 'auth_token';

/**
 * The refresh token lives in its own cookie. It is only ever sent to the refresh route
 * (and its sub-paths), so ordinary API calls never carry it and a leaked access-token
 * request cannot be turned into a new session.
 */
export const refreshCookieName =
  process.env.REFRESH_COOKIE_NAME || 'refresh_token';
export const refreshCookiePath = '/api/v1/users/refresh';

function isSecure(request: NextRequest) {
  return (
    request.nextUrl.protocol === 'https:' ||
    request.headers.get('x-forwarded-proto') === 'https'
  );
}

export function sessionCookieOptions(request: NextRequest) {
  return {
    httpOnly: true,
    sameSite: 'lax' as const,
    secure: isSecure(request),
    path: '/',
  };
}

/** HttpOnly, SameSite=Strict, Secure behind HTTPS, scoped to the refresh route. */
export function refreshCookieOptions(request: NextRequest) {
  return {
    httpOnly: true,
    sameSite: 'strict' as const,
    secure: isSecure(request),
    path: refreshCookiePath,
  };
}

interface CookieJar {
  set(name: string, value: string, options: Record<string, unknown>): unknown;
}

/** Sets the access cookie (a session cookie) and, when the upstream issued one, the refresh cookie. */
export function writeSessionCookies(
  jar: CookieJar,
  request: NextRequest,
  tokens: { accessToken: string; refreshToken?: string; refreshExpiresIn?: number },
) {
  jar.set(sessionCookieName, tokens.accessToken, sessionCookieOptions(request));
  if (!tokens.refreshToken) return;
  const options: Record<string, unknown> = refreshCookieOptions(request);
  if (tokens.refreshExpiresIn && tokens.refreshExpiresIn > 0) {
    options.maxAge = Math.floor(tokens.refreshExpiresIn);
  }
  jar.set(refreshCookieName, tokens.refreshToken, options);
}

/** Clears both cookies. Deleting a cookie needs the same path it was set with. */
export function clearSessionCookies(jar: CookieJar, request: NextRequest) {
  jar.set(sessionCookieName, '', { ...sessionCookieOptions(request), maxAge: 0 });
  jar.set(refreshCookieName, '', { ...refreshCookieOptions(request), maxAge: 0 });
}
