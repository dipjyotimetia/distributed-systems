import { NextRequest } from 'next/server';
import { forwardFinancialRequest } from '@/lib/api/financial-proxy';

export const runtime = 'nodejs';

export function GET(request: NextRequest) {
  const query = new URLSearchParams();
  for (const name of ['start', 'end', 'accountId']) {
    const value = request.nextUrl.searchParams.get(name);
    if (value) query.set(name, value);
  }
  const search = query.size > 0 ? `?${query}` : '';
  return forwardFinancialRequest(
    request,
    `/api/v1/transactions/spending${search}`,
  );
}
