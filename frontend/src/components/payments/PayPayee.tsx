'use client';

import { FormEvent, useState } from 'react';
import Link from 'next/link';
import { CircleCheck, Clock } from 'lucide-react';
import Button from '@/components/ui/Button';
import Input from '@/components/ui/Input';
import { Alert } from '@/components/ui/Feedback';
import type { Account } from '@/lib/api/accounts';
import { BankingError } from '@/lib/api/banking-request';
import {
  PayeesAPI,
  railLabels,
  type Payee,
  type PayeePaymentRequest,
} from '@/lib/api/payees';
import type { Transaction } from '@/lib/api/transactions';
import {
  accountName,
  availableFunds,
  formatDateTime,
  formatMoney,
  maskAccount,
} from '@/lib/format';

const referenceLimit: Record<Payee['rail'], number> = {
  ACCOUNT: 18,
  PAYID: 280,
  BPAY: 0,
};

const attemptKey = (payeeId: string) => `banking.payee-payment.${payeeId}`;

/**
 * The idempotency key for this payment. A payment that got no answer keeps its key, so sending
 * the same payment again (even after a reload) cannot pay twice. Any other payment is new.
 */
function keyFor(request: PayeePaymentRequest) {
  const wanted = JSON.stringify(request);
  try {
    const saved = JSON.parse(
      sessionStorage.getItem(attemptKey(request.payeeId)) ?? 'null',
    );
    if (saved?.request === wanted && typeof saved.key === 'string')
      return saved.key as string;
  } catch {
    // Nothing usable was saved, so this is a new payment.
  }
  const key = crypto.randomUUID();
  // If this throws, the payment is not sent: without a saved key a retry could pay twice.
  sessionStorage.setItem(
    attemptKey(request.payeeId),
    JSON.stringify({ request: wanted, key }),
  );
  return key;
}

function Row({
  label,
  children,
}: {
  label: string;
  children: React.ReactNode;
}) {
  return (
    <div className='flex justify-between gap-6 py-3'>
      <dt className='text-ink/65'>{label}</dt>
      <dd className='break-words text-right font-medium text-ink'>
        {children}
      </dd>
    </div>
  );
}

/** One payment to a saved payee: enter it, check it, then a receipt. */
export default function PayPayee({
  payee,
  accounts,
  fromAccountId,
  onPaid,
  onDone,
}: {
  payee: Payee;
  /** Active Australian dollar accounts, which are the ones that can pay. */
  accounts: Account[];
  fromAccountId?: number;
  onPaid: () => void;
  onDone: () => void;
}) {
  const [accountId, setAccountId] = useState(
    accounts.find(account => account.id === fromAccountId)?.id ??
      accounts[0]?.id,
  );
  const [amount, setAmount] = useState('');
  const [reference, setReference] = useState('');
  const [step, setStep] = useState<'enter' | 'review'>('enter');
  const [amountError, setAmountError] = useState<string>();
  const [sending, setSending] = useState(false);
  const [error, setError] = useState<{ title: string; message: string }>();
  const [receipt, setReceipt] = useState<Transaction>();

  const account = accounts.find(item => item.id === accountId);
  const maxReference = referenceLimit[payee.rail];
  const cleanAmount = amount.replace(/[$,\s]/g, '');

  function review(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setError(undefined);
    if (!account) return;
    if (!/^\d{1,9}(\.\d{1,2})?$/.test(cleanAmount) || Number(cleanAmount) <= 0)
      setAmountError('Enter an amount in dollars and cents, like 84.50');
    else if (Number(cleanAmount) > availableFunds(account))
      setAmountError(
        `You have ${formatMoney(availableFunds(account))} available in this account`,
      );
    else {
      setAmountError(undefined);
      setStep('review');
    }
  }

  async function pay() {
    if (!account || sending) return;
    const message = reference.trim();
    const request: PayeePaymentRequest = {
      fromAccountId: account.id,
      payeeId: payee.id,
      amount: Number(cleanAmount).toFixed(2),
      ...(message ? { reference: message } : {}),
    };
    setError(undefined);
    setSending(true);
    try {
      let key: string;
      try {
        key = keyFor(request);
      } catch {
        setError({
          title: 'Payment not sent',
          message:
            'This browser could not save the payment, so we did not send it.',
        });
        return;
      }
      const paid = await PayeesAPI.pay(request, key);
      sessionStorage.removeItem(attemptKey(payee.id));
      setReceipt(paid);
      onPaid();
    } catch (failure) {
      if (failure instanceof BankingError && failure.refused) {
        sessionStorage.removeItem(attemptKey(payee.id));
        setError({ title: 'Payment not made', message: failure.message });
      } else {
        setError({
          title: 'We’re not sure this payment went through',
          message:
            'Select Pay again to check. It is the same payment, so you won’t pay twice.',
        });
      }
    } finally {
      setSending(false);
    }
  }

  const heading = `Pay ${payee.name}`;
  const panel = 'rounded-3xl border border-line bg-surface p-5 sm:p-6';

  if (receipt) {
    const held = receipt.status === 'HELD';
    const Icon = held ? Clock : CircleCheck;
    return (
      <section className={panel} aria-labelledby='receipt-heading'>
        <div role='status' className='flex items-start gap-3'>
          <Icon
            className={`mt-0.5 h-7 w-7 shrink-0 ${held ? 'text-sky-700' : 'text-emerald-700'}`}
            aria-hidden='true'
          />
          <div>
            <h2 id='receipt-heading' className='text-lg font-semibold text-ink'>
              {held ? 'Payment under review' : 'Payment sent'}
            </h2>
            <p className='text-sm text-ink/70'>
              {held
                ? 'We’ve set the money aside while we check this payment. You can follow it in your activity.'
                : `${formatMoney(receipt.amount)} is on its way to ${payee.name}.`}
            </p>
          </div>
        </div>
        <dl className='mt-4 divide-y divide-line text-sm'>
          <Row label='Amount'>{formatMoney(receipt.amount)}</Row>
          <Row label='To'>
            {payee.name}
            <span className='block font-normal text-ink/65'>
              {payee.destination}
            </span>
          </Row>
          {account && (
            <Row label='From'>
              {accountName(account)} {maskAccount(account.accountNumber)}
            </Row>
          )}
          {reference.trim() && <Row label='Reference'>{reference.trim()}</Row>}
          <Row label='Date'>{formatDateTime(receipt.createdAt)}</Row>
          <Row label='Receipt number'>{receipt.id}</Row>
        </dl>
        <div className='mt-5 flex flex-wrap items-center gap-4'>
          <Button onClick={onDone}>Make another payment</Button>
          <Link
            href='/transactions'
            className='text-sm font-medium text-brass hover:text-ink'
          >
            View activity
          </Link>
        </div>
      </section>
    );
  }

  if (step === 'review' && account) {
    return (
      <section className={panel} aria-labelledby='review-heading'>
        <h2 id='review-heading' className='text-lg font-semibold text-ink'>
          Check your payment
        </h2>
        <p className='money mt-3 text-4xl font-semibold tracking-tight text-ink'>
          {formatMoney(Number(cleanAmount))}
        </p>
        <dl className='mt-3 divide-y divide-line text-sm'>
          <Row label='To'>
            {payee.name}
            <span className='block font-normal text-ink/65'>
              {payee.destination}
            </span>
          </Row>
          <Row label='From'>
            {accountName(account)} {maskAccount(account.accountNumber)}
          </Row>
          {reference.trim() && <Row label='Reference'>{reference.trim()}</Row>}
          <Row label='Available after'>
            {formatMoney(availableFunds(account) - Number(cleanAmount))}
          </Row>
        </dl>
        <Alert tone='info' className='mt-3'>
          Payments can&apos;t be cancelled once they&apos;re sent. If someone is
          rushing you to pay, stop and check first.
        </Alert>
        {error && (
          <Alert className='mt-3' title={error.title}>
            {error.message}
          </Alert>
        )}
        <div className='mt-5 flex flex-wrap gap-3'>
          <Button onClick={pay} isLoading={sending}>
            Pay {formatMoney(Number(cleanAmount))}
          </Button>
          <Button
            variant='outline'
            disabled={sending}
            onClick={() => {
              setError(undefined);
              setStep('enter');
            }}
          >
            Change
          </Button>
        </div>
      </section>
    );
  }

  return (
    <form
      onSubmit={review}
      className={`space-y-5 ${panel}`}
      aria-labelledby='pay-heading'
      noValidate
    >
      <div>
        <h2 id='pay-heading' className='text-lg font-semibold text-ink'>
          {heading}
        </h2>
        <p className='mt-0.5 text-sm text-ink/65'>
          {railLabels[payee.rail]} · {payee.destination}
        </p>
      </div>
      {accounts.length === 0 ? (
        <Alert tone='info'>
          You need an active Australian dollar account to pay someone.{' '}
          <Link href='/accounts/new' className='font-medium underline'>
            Open an account
          </Link>
        </Alert>
      ) : (
        <>
          <div className='space-y-1'>
            <label
              htmlFor='pay-from'
              className='block text-sm font-medium text-ink'
            >
              From
            </label>
            <select
              id='pay-from'
              value={accountId}
              onChange={event => setAccountId(Number(event.target.value))}
              className='block w-full rounded-xl border border-line bg-surface px-3 py-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
            >
              {accounts.map(item => (
                <option key={item.id} value={item.id}>
                  {accountName(item)} {maskAccount(item.accountNumber)} ·{' '}
                  {formatMoney(availableFunds(item))} available
                </option>
              ))}
            </select>
          </div>
          <Input
            label='Amount'
            inputMode='decimal'
            placeholder='0.00'
            autoComplete='off'
            value={amount}
            onChange={event => {
              setAmount(event.target.value);
              setAmountError(undefined);
            }}
            error={amountError}
            aria-invalid={Boolean(amountError)}
          />
          {maxReference > 0 && (
            <Input
              label='Reference (optional)'
              maxLength={maxReference}
              autoComplete='off'
              helperText={`${payee.name} will see this. Up to ${maxReference} characters.`}
              value={reference}
              onChange={event => setReference(event.target.value)}
            />
          )}
          <Button type='submit'>Review payment</Button>
        </>
      )}
    </form>
  );
}
