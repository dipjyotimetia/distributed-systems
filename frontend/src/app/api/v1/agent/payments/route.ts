import { NextRequest } from 'next/server';
import { forwardAgentRequest } from '@/lib/api/agent-proxy';

export const runtime = 'nodejs';

export const GET = (request: NextRequest) =>
  forwardAgentRequest(request, 'ai-service', '/api/v1/agent/payments');
