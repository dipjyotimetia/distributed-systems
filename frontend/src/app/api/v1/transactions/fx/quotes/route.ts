import { NextRequest } from 'next/server';
import { forwardFinancialRequest } from '@/lib/api/financial-proxy';

// Force Node.js runtime for OpenTelemetry compatibility
export const runtime = 'nodejs';

// Locks an FX rate for a transfer between accounts in different currencies.
export async function POST(request: NextRequest) {
  return forwardFinancialRequest(request, '/api/v1/transactions/fx/quotes');
}
