import { bankingRequest } from './banking-request';
import type { Account } from './accounts';

// Shapes from contracts/openapi/accounts.yaml.
export type CreditCardStatement = {
  statementDate: string;
  dueDate: string;
  closingBalance: number;
  minimumDue: number;
  paid: number;
  remaining: number;
  minimumRemaining: number;
  outcome?: 'NOTHING_DUE' | 'PAID' | 'MINIMUM' | 'MISSED' | null;
};

export type CreditCardActivity = {
  id: number;
  postedAt: string;
  amount: number;
  source: string;
  description?: string | null;
};

export type CreditCard = {
  accountId: number;
  annualRate: number;
  creditLimit: number;
  owing: number;
  available: number;
  lateFee: number;
  chargingInterest: boolean;
  interestToDate: number;
  statement?: CreditCardStatement | null;
  activity: CreditCardActivity[];
};

export type CreditCardApplication = {
  requestedLimit: number;
  monthlyIncome: number;
  monthlyExpenses: number;
};

export type CreditCardDecision = {
  approved: boolean;
  maximumLimit: number;
  account?: Account | null;
};

/** The range new cards are offered in (credit-card.* in accounts-service). */
export const LIMITS = { min: 1000, max: 20000 };

export const CreditCardsAPI = {
  get: (accountId: number) =>
    bankingRequest<CreditCard>(`/api/v1/accounts/${accountId}/credit-card`, {
      fallback: 'Your credit card details could not be loaded.',
    }),
  apply: (application: CreditCardApplication) =>
    bankingRequest<CreditCardDecision>('/api/v1/accounts/credit-cards', {
      method: 'POST',
      body: application,
      fallback: 'We couldn’t process your application. Please try again.',
    }),
};
