import { NextRequest, NextResponse } from 'next/server';
import { sessionCookieName } from '@/lib/auth/session';
import { HSTS_VALUE, isHttps } from '@/lib/security/headers';

// Structured request log line; runs in the Next.js proxy (Node.js runtime)
const logApiRequest = (
  method: string,
  url: string,
  userAgent?: string,
  ip?: string,
) => {
  const logEntry = {
    timestamp: new Date().toISOString(),
    level: 'info',
    service: 'frontend',
    message: 'API Request',
    type: 'api_request',
    method,
    url,
    userAgent,
    ip,
  };

  // Output as structured JSON that will appear in pod logs
  console.log(JSON.stringify(logEntry));
};

export function proxy(request: NextRequest) {
  const isApi = request.nextUrl.pathname.startsWith('/api/');

  // Only log API requests
  if (isApi) {
    const method = request.method;
    const url = request.nextUrl.pathname + request.nextUrl.search;
    const userAgent = request.headers.get('user-agent') || undefined;
    const forwarded = request.headers.get('x-forwarded-for') || undefined;

    // Use simple logging instead of winston logger
    logApiRequest(method, url, userAgent, forwarded);
  }

  let response: NextResponse;
  const token = request.cookies.get(sessionCookieName)?.value;
  if (isApi && token && !request.headers.has('authorization')) {
    const headers = new Headers(request.headers);
    headers.set('authorization', `Bearer ${token}`);
    response = NextResponse.next({ request: { headers } });
  } else {
    response = NextResponse.next();
  }

  if (isHttps(request)) {
    response.headers.set('Strict-Transport-Security', HSTS_VALUE);
  }
  return response;
}

export const config = {
  matcher: [
    // API routes (logging, session cookie to Authorization) and every page (HSTS), but not
    // build assets, which carry no state.
    '/((?!_next/static|_next/image|favicon.ico).*)',
  ],
};
