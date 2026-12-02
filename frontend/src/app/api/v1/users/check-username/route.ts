import { NextRequest, NextResponse } from 'next/server';
import { tracedFetch } from '@/lib/api/trace-proxy';
import { clientForwardingHeaders } from '@/lib/api/forwarded';

export const runtime = 'nodejs';

const API_GATEWAY_URL = process.env.API_GATEWAY_URL || 'http://localhost:8080';

export async function GET(request: NextRequest) {
  try {
    const { searchParams } = new URL(request.url);
    const username = searchParams.get('username');

    if (!username) {
      return NextResponse.json(
        { message: 'Username parameter is required' },
        { status: 400 },
      );
    }

    const response = await tracedFetch(
      request,
      `${API_GATEWAY_URL}/api/v1/users/check-username?username=${encodeURIComponent(username)}`,
      {
        method: 'GET',
        headers: {
          'Content-Type': 'application/json',
          ...clientForwardingHeaders(request),
        },
      },
    );
    const data = await response.json();
    return NextResponse.json(data, { status: response.status });
  } catch (error) {
    console.error('Check username proxy error:', error);
    return NextResponse.json(
      { message: 'Internal server error' },
      { status: 500 },
    );
  }
}
