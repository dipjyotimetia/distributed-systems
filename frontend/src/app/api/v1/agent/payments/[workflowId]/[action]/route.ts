import { NextRequest } from 'next/server';
import {
  forwardAgentRequest,
  notFound,
  workflowIdPattern,
} from '@/lib/api/agent-proxy';

export const runtime = 'nodejs';

export async function POST(
  request: NextRequest,
  { params }: { params: Promise<{ workflowId: string; action: string }> },
) {
  const { workflowId, action } = await params;
  if (
    !workflowIdPattern.test(workflowId) ||
    (action !== 'confirm' && action !== 'reject')
  ) {
    return notFound();
  }
  return forwardAgentRequest(
    request,
    'ai-service',
    `/api/v1/agent/payments/${workflowId}/${action}`,
  );
}
