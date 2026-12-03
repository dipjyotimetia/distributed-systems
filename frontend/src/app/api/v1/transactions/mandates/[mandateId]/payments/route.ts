import { NextRequest } from 'next/server';
import {
  forwardAgentRequest,
  mandateIdPattern,
  notFound,
} from '@/lib/api/agent-proxy';

export const runtime = 'nodejs';

export async function GET(
  request: NextRequest,
  { params }: { params: Promise<{ mandateId: string }> },
) {
  const { mandateId } = await params;
  if (!mandateIdPattern.test(mandateId)) return notFound();
  return forwardAgentRequest(
    request,
    'gateway',
    `/api/v1/transactions/mandates/${mandateId}/payments`,
  );
}
