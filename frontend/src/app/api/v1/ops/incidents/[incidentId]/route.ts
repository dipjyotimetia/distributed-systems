import { NextRequest } from 'next/server';
import {
  forwardAgentRequest,
  incidentIdPattern,
  notFound,
} from '@/lib/api/agent-proxy';

export const runtime = 'nodejs';

export async function GET(
  request: NextRequest,
  { params }: { params: Promise<{ incidentId: string }> },
) {
  const { incidentId } = await params;
  if (!incidentIdPattern.test(incidentId)) return notFound();
  return forwardAgentRequest(
    request,
    'ai-service',
    `/api/v1/ops/incidents/${encodeURIComponent(incidentId)}`,
  );
}
