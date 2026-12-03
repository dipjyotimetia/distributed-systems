import { NextRequest, NextResponse } from 'next/server';
import { call } from '@/lib/grpc/banking';
import { authorization, grpcResponse } from '@/lib/grpc/http';

// Explicit decision intents (kyc.v1.DecideAction without its prefix). Without one
// the request keeps the legacy `approve` meaning.
const actions = new Set([
  'APPROVE',
  'REJECT',
  'WITHDRAW_PROPOSAL',
  'APPROVE_PROPOSAL',
  'REJECT_PROPOSAL',
]);

export async function GET(request: NextRequest) {
  return grpcResponse(call('kyc', 'Queue', authorization(request), {}));
}

export async function POST(request: NextRequest) {
  const body = await request.json();
  const decision: Record<string, unknown> = {
    caseId: body.caseId,
    approve: body.approve,
  };
  if (body.action !== undefined) {
    if (typeof body.action !== 'string' || !actions.has(body.action)) {
      return NextResponse.json(
        { message: 'unknown decision action' },
        { status: 400 },
      );
    }
    decision.action = `DECIDE_ACTION_${body.action}`;
    if (body.expectedProposedBy !== undefined) {
      decision.expectedProposedBy = String(body.expectedProposedBy);
    }
  }
  return grpcResponse(call('kyc', 'Decide', authorization(request), decision));
}
