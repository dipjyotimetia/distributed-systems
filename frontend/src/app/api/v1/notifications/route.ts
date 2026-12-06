import { NextRequest } from 'next/server';
import { forwardFinancialRequest } from '@/lib/api/financial-proxy';

/**
 * The signed-in customer's notification inbox. The request goes through the API gateway like
 * every other banking call; the gateway validates the JWT and notification-service returns
 * only the caller's notifications.
 */
export async function GET(request: NextRequest) {
  return forwardFinancialRequest(request, '/api/v1/notifications/me');
}
