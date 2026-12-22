import type {
  Biller,
  Payee as ContractPayee,
  PayeeCreateRequest,
  PayeeNameCheck,
  PayeeNameCheckRequest,
  PayeePaymentRequest,
  ScheduledPayment as ContractScheduledPayment,
  ScheduledPaymentRequest as ContractScheduledPaymentRequest,
} from '@/gen/openapi/transactions/src';
import { bankingRequest } from './banking-request';
import type { Transaction } from './transactions';

/** The payee as it arrives over JSON: the generated type holds a parsed date. */
export type Payee = Omit<ContractPayee, 'createdAt'> & { createdAt: string };
export type { Biller, PayeeCreateRequest, PayeeNameCheck, PayeePaymentRequest };

/** A schedule as it arrives over JSON, where dates are "2026-12-24" strings. */
export type ScheduledPayment = Omit<
  ContractScheduledPayment,
  'startDate' | 'endDate' | 'nextDate' | 'lastRun'
> & {
  startDate: string;
  endDate?: string | null;
  nextDate?: string | null;
  lastRun?: Omit<NonNullable<ContractScheduledPayment['lastRun']>, 'date'> & {
    date: string;
  };
};
export type ScheduledPaymentRequest = Omit<
  ContractScheduledPaymentRequest,
  'startDate' | 'endDate'
> & { startDate: string; endDate?: string };
export type PaymentFrequency = ScheduledPayment['frequency'];

const base = '/api/v1/transactions';

export const PayeesAPI = {
  list: () =>
    bankingRequest<Payee[]>(`${base}/payees`, {
      fallback: 'Your payees could not be loaded.',
    }),
  create: (payee: PayeeCreateRequest) =>
    bankingRequest<Payee>(`${base}/payees`, {
      method: 'POST',
      body: payee,
      fallback: 'The payee could not be saved. Please try again.',
    }),
  remove: (id: string) =>
    bankingRequest<void>(`${base}/payees/${id}`, {
      method: 'DELETE',
      fallback: 'The payee could not be removed. Please try again.',
    }),
  checkName: (request: PayeeNameCheckRequest) =>
    bankingRequest<PayeeNameCheck>(`${base}/payees/name-check`, {
      method: 'POST',
      body: request,
      fallback: 'The name could not be checked right now.',
    }),
  scheduled: () =>
    bankingRequest<ScheduledPayment[]>(`${base}/scheduled-payments`, {
      fallback: 'Your scheduled payments could not be loaded.',
    }),
  schedule: (payment: ScheduledPaymentRequest, idempotencyKey: string) =>
    bankingRequest<ScheduledPayment>(`${base}/scheduled-payments`, {
      method: 'POST',
      body: payment,
      idempotencyKey,
      fallback: 'We did not get an answer about this payment.',
    }),
  cancelScheduled: (id: string) =>
    bankingRequest<void>(`${base}/scheduled-payments/${id}`, {
      method: 'DELETE',
      fallback: 'The payment could not be cancelled. Please try again.',
    }),
  biller: (code: string) =>
    bankingRequest<Biller>(`${base}/billers/${code}`, {
      fallback: 'The biller could not be checked right now.',
    }),
  pay: (payment: PayeePaymentRequest, idempotencyKey: string) =>
    bankingRequest<Transaction>(`${base}/payments`, {
      method: 'POST',
      body: payment,
      idempotencyKey,
      fallback: 'We did not get an answer about this payment.',
    }),
};

export const railLabels: Record<Payee['rail'], string> = {
  ACCOUNT: 'BSB and account',
  PAYID: 'PayID',
  BPAY: 'BPAY',
};

export const frequencyLabels: Record<PaymentFrequency, string> = {
  ONCE: 'Once',
  WEEKLY: 'Every week',
  FORTNIGHTLY: 'Every fortnight',
  MONTHLY: 'Every month',
  QUARTERLY: 'Every 3 months',
};
