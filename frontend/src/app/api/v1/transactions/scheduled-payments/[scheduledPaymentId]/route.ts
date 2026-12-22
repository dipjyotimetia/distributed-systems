import { NextRequest, NextResponse } from 'next/server';
import { forwardFinancialRequest, uuidPath } from '@/lib/api/financial-proxy';

export const runtime = 'nodejs';

export async function DELETE(
  request: NextRequest,
  { params }: { params: Promise<{ scheduledPaymentId: string }> },
) {
  const { scheduledPaymentId } = await params;
  if (!uuidPath.test(scheduledPaymentId))
    return NextResponse.json({ code: 'NOT_FOUND' }, { status: 404 });
  return forwardFinancialRequest(
    request,
    `/api/v1/transactions/scheduled-payments/${scheduledPaymentId}`,
  );
}
