import { NextRequest } from 'next/server';
import { forwardAgentRequest } from '@/lib/api/agent-proxy';

export const runtime = 'nodejs';

export const GET = (request: NextRequest) =>
  forwardAgentRequest(request, 'gateway', '/api/v1/transactions/mandates');
export const POST = GET;
