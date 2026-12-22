import type {
  Biller,
  Payee as ContractPayee,
  PayeeCreateRequest,
  PayeePaymentRequest,
} from '@/gen/openapi/transactions/src';
import { bankingRequest } from './banking-request';
import type { Transaction } from './transactions';

/** The payee as it arrives over JSON: the generated type holds a parsed date. */
export type Payee = Omit<ContractPayee, 'createdAt'> & { createdAt: string };
export type { Biller, PayeeCreateRequest, PayeePaymentRequest };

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
