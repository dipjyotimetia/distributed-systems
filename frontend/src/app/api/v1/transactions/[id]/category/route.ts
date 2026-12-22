import { NextRequest, NextResponse } from 'next/server';
import { forwardFinancialRequest } from '@/lib/api/financial-proxy';

export const runtime = 'nodejs';

export async function PATCH(
  request: NextRequest,
  { params }: { params: Promise<{ id: string }> },
) {
  const { id } = await params;
  if (!/^[1-9][0-9]{0,18}$/.test(id))
    return NextResponse.json({ code: 'NOT_FOUND' }, { status: 404 });
  return forwardFinancialRequest(
    request,
    `/api/v1/transactions/${id}/category`,
  );
}
