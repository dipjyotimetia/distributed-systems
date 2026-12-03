import { NextRequest } from 'next/server';
import { forwardAgentRequest } from '@/lib/api/agent-proxy';

export const runtime = 'nodejs';

export async function GET(request: NextRequest) {
  const limit = request.nextUrl.searchParams.get('limit');
  const search = limit && /^[0-9]{1,2}$/.test(limit) ? `?limit=${limit}` : '';
  return forwardAgentRequest(
    request,
    'ai-service',
    '/api/v1/ops/incidents',
    search,
  );
}
