import { NextRequest, NextResponse } from 'next/server';
import { forwardFinancialRequest, uuidPath } from '@/lib/api/financial-proxy';

export const runtime = 'nodejs';

export async function POST(
  request: NextRequest,
  { params }: { params: Promise<{ id: string }> },
) {
  const { id } = await params;
  if (!uuidPath.test(id))
    return NextResponse.json({ code: 'NOT_FOUND' }, { status: 404 });
  return forwardFinancialRequest(
    request,
    `/api/v1/openbanking/consents/${id}/revoke`,
  );
}
