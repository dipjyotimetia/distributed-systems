import { NextRequest, NextResponse } from 'next/server';
import { clearSessionCookies } from '@/lib/auth/session';

// Clears the access and refresh cookies. The refresh cookie is only sent to the refresh
// route, so revoking the token upstream is done by DELETE /api/v1/users/refresh.
export function POST(request: NextRequest) {
  const response = new NextResponse(null, { status: 204 });
  clearSessionCookies(response.cookies, request);
  return response;
}
