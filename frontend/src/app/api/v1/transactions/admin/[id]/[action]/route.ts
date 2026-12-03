import { NextRequest } from 'next/server';
import {
  forwardAgentRequest,
  notFound,
  transactionIdPattern,
} from '@/lib/api/agent-proxy';

export const runtime = 'nodejs';

// Operators read the review context and the advisory AI review, and take the existing release
// or reject decision. The AI review is write-protected upstream (PUT is AI_REVIEWER only), so
// no write for it is proxied here.
const reads = new Set(['review-context', 'ai-review']);
const decisions = new Set(['release', 'reject']);

async function forward(
  request: NextRequest,
  { params }: { params: Promise<{ id: string; action: string }> },
) {
  const { id, action } = await params;
  const allowed =
    request.method === 'GET' ? reads.has(action) : decisions.has(action);
  if (!transactionIdPattern.test(id) || !allowed) return notFound();
  return forwardAgentRequest(
    request,
    'gateway',
    `/api/v1/transactions/admin/${id}/${action}`,
  );
}

export const GET = forward;
export const POST = forward;
