import { NextRequest, NextResponse } from 'next/server';
import { forwardFinancialRequest } from '@/lib/api/financial-proxy';

export const runtime = 'nodejs';

export async function GET(
  request: NextRequest,
  { params }: { params: Promise<{ billerCode: string }> },
) {
  const { billerCode } = await params;
  if (!/^[0-9]{3,10}$/.test(billerCode))
    return NextResponse.json({ code: 'BILLER_NOT_FOUND' }, { status: 404 });
  return forwardFinancialRequest(
    request,
    `/api/v1/transactions/billers/${billerCode}`,
  );
}
