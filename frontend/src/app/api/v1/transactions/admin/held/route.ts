import { NextRequest } from 'next/server';
import {
  forwardAgentRequest,
  transactionIdPattern,
} from '@/lib/api/agent-proxy';

export const runtime = 'nodejs';

const limitPattern = /^[1-9][0-9]{0,2}$/;

// Operators list HELD transfers (ADMIN only upstream). Only well-formed limit and beforeId
// values are forwarded; anything else is dropped so the upstream defaults apply.
export async function GET(request: NextRequest) {
  const params = new URLSearchParams();
  const limit = request.nextUrl.searchParams.get('limit');
  const beforeId = request.nextUrl.searchParams.get('beforeId');
  if (limit && limitPattern.test(limit)) params.set('limit', limit);
  if (beforeId && transactionIdPattern.test(beforeId)) {
    params.set('beforeId', beforeId);
  }
  const search = params.size > 0 ? `?${params.toString()}` : '';
  return forwardAgentRequest(
    request,
    'gateway',
    '/api/v1/transactions/admin/held',
    search,
  );
}
