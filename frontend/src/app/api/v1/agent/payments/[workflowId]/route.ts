import { NextRequest } from 'next/server';
import {
  forwardAgentRequest,
  notFound,
  workflowIdPattern,
} from '@/lib/api/agent-proxy';

export const runtime = 'nodejs';

export async function GET(
  request: NextRequest,
  { params }: { params: Promise<{ workflowId: string }> },
) {
  const { workflowId } = await params;
  if (!workflowIdPattern.test(workflowId)) return notFound();
  return forwardAgentRequest(
    request,
    'ai-service',
    `/api/v1/agent/payments/${workflowId}`,
  );
}
