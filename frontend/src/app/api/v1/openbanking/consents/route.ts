import { NextRequest } from 'next/server';
import { forwardFinancialRequest } from '@/lib/api/financial-proxy';

export const runtime = 'nodejs';

export const GET = (request: NextRequest) =>
  forwardFinancialRequest(request, '/api/v1/openbanking/consents');
export const POST = GET;
