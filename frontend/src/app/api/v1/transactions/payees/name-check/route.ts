import { NextRequest } from 'next/server';
import { forwardFinancialRequest } from '@/lib/api/financial-proxy';

export const runtime = 'nodejs';

export const POST = (request: NextRequest) =>
  forwardFinancialRequest(request, '/api/v1/transactions/payees/name-check');
