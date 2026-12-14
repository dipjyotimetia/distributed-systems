import { NextRequest, NextResponse } from 'next/server';
import { withTraceparent } from '@/lib/api/trace-proxy';

// Force Node.js runtime for OpenTelemetry compatibility
export const runtime = 'nodejs';

const API_GATEWAY_URL = process.env.API_GATEWAY_URL || 'http://localhost:8080';

export async function GET(request: NextRequest) {
  let proxy: ReturnType<typeof withTraceparent> | undefined;
  try {
    const authHeader = request.headers.get('authorization');

    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      ...(authHeader && { Authorization: authHeader }),
    };
    proxy = withTraceparent(request, headers, 'frontend.proxy');
    const response = await fetch(`${API_GATEWAY_URL}/api/v1/users/profile`, {
      method: 'GET',
      headers,
    });
    proxy.end(response.status);

    const contentType = response.headers.get('content-type');
    return new NextResponse(response.body, {
      status: response.status,
      headers: contentType ? { 'Content-Type': contentType } : undefined,
    });
  } catch (error) {
    proxy?.end(undefined, error);
    console.error('Profile proxy error:', error);
    return NextResponse.json(
      { message: 'Internal server error' },
      { status: 500 },
    );
  }
}

export async function PATCH(request: NextRequest) {
  let proxy: ReturnType<typeof withTraceparent> | undefined;
  try {
    const authHeader = request.headers.get('authorization');
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      ...(authHeader && { Authorization: authHeader }),
    };
    proxy = withTraceparent(request, headers, 'frontend.proxy');
    const response = await fetch(`${API_GATEWAY_URL}/api/v1/users/profile`, {
      method: 'PATCH',
      headers,
      body: await request.text(),
    });
    proxy.end(response.status);
    const contentType = response.headers.get('content-type');
    return new NextResponse(response.body, {
      status: response.status,
      headers: contentType ? { 'Content-Type': contentType } : undefined,
    });
  } catch (error) {
    proxy?.end(undefined, error);
    console.error('Profile update proxy error:', error);
    return NextResponse.json(
      { message: 'Internal server error' },
      { status: 500 },
    );
  }
}
