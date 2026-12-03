'use client';

import React, { useCallback, useEffect, useRef, useState } from 'react';
import Button from '@/components/ui/Button';
import type { Account } from '@/lib/api/accounts';
import {
  currencyDecimals,
  describeFxFailure,
  isValidAmount,
  quoteTtlMs,
  requestFxQuote,
  submitQuotedTransfer,
  type FxFailure,
} from '@/lib/api/fx-transfer';
import type {
  FxQuote,
  TransactionResponse,
} from '@/gen/openapi/transactions/src';

interface Props {
  from: Account;
  to: Account;
  /** The amount in the source account's currency, as typed. */
  amount: string;
  description: string;
  disabled?: boolean;
  /** Called once the transfer was accepted, so the caller can lock its inputs. */
  onSettled?: () => void;
}

interface ActiveQuote {
  quote: FxQuote;
  /** Browser clock time at which the quote stops being usable. */
  deadline: number;
  /** One idempotency key per quote, so a retried confirmation replays instead of consuming another quote. */
  key: string;
}

function money(value: string | number, currency: string): string {
  return new Intl.NumberFormat('en-US', { style: 'currency', currency }).format(
    Number(value),
  );
}

/**
 * Cross-currency transfer: the customer gets an exchange rate quote (rate, amount that arrives, expiry), confirms
 * it, and the transfer is sent with the quote id. An expired or already used quote is reported and replaced with a
 * new one on request.
 */
/**
 * A quote prices one amount between two accounts. Render this with a `key` made of the two account ids and the
 * amount so that changing any of them discards the quote.
 */
const FxTransferPanel: React.FC<Props> = ({
  from,
  to,
  amount,
  description,
  disabled,
  onSettled,
}) => {
  const [active, setActive] = useState<ActiveQuote | null>(null);
  const [now, setNow] = useState(() => Date.now());
  const [busy, setBusy] = useState<'quoting' | 'sending' | null>(null);
  const [failure, setFailure] = useState<FxFailure | null>(null);
  const [result, setResult] = useState<TransactionResponse | null>(null);
  const request = useRef(0);

  useEffect(() => {
    if (!active) return;
    const timer = setInterval(() => setNow(Date.now()), 250);
    return () => clearInterval(timer);
  }, [active]);

  const validAmount = isValidAmount(amount, from.currency);
  const tooPrecise =
    /^[0-9]+[.][0-9]+$/.test(amount) &&
    amount.split('.')[1].length > currencyDecimals(from.currency);
  const secondsLeft = active
    ? Math.max(0, Math.ceil((active.deadline - now) / 1000))
    : 0;
  const expired = Boolean(active) && now >= (active?.deadline ?? 0);

  const getQuote = useCallback(async () => {
    const ticket = ++request.current;
    setBusy('quoting');
    setFailure(null);
    setActive(null);
    try {
      const quote = await requestFxQuote({
        sourceCurrency: from.currency,
        targetCurrency: to.currency,
        sourceAmount: amount,
      });
      if (ticket !== request.current) return;
      setActive({
        quote,
        deadline: Date.now() + quoteTtlMs(quote),
        key: crypto.randomUUID(),
      });
    } catch (error) {
      if (ticket !== request.current) return;
      setFailure(await describeFxFailure(error));
    } finally {
      if (ticket === request.current) setBusy(null);
    }
  }, [amount, from.currency, to.currency]);

  const confirm = useCallback(async () => {
    if (!active) return;
    const ticket = ++request.current;
    setBusy('sending');
    setFailure(null);
    try {
      const response = await submitQuotedTransfer({
        fromAccountId: from.id,
        toAccountId: to.id,
        amount,
        description: description.trim() || undefined,
        quoteId: active.quote.quoteId,
        idempotencyKey: active.key,
      });
      setResult(response);
      setActive(null);
      onSettled?.();
    } catch (error) {
      const described = await describeFxFailure(error, {
        idempotencyKeySent: true,
      });
      if (ticket !== request.current) return;
      setFailure(described);
      if (described.requote) setActive(null);
    } finally {
      if (ticket === request.current) setBusy(null);
    }
  }, [active, amount, description, from.id, to.id, onSettled]);

  if (result) {
    const held = result.status === 'HELD';
    return (
      <div
        role='status'
        className='space-y-1 rounded-2xl border border-line bg-surface p-4 text-sm text-ink'
      >
        <p className='font-medium'>
          {held
            ? 'Transfer received and held for review. The exchange rate is locked.'
            : result.status === 'COMPLETED'
              ? 'Transfer completed.'
              : 'Transfer accepted.'}
        </p>
        {result.fxConvertedAmount && result.fxTargetCurrency && (
          <p>
            {money(
              result.amount ?? amount,
              result.fxSourceCurrency ?? from.currency,
            )}{' '}
            sent, {money(result.fxConvertedAmount, result.fxTargetCurrency)}{' '}
            {held ? 'to arrive' : 'received'}
            {result.fxRate ? ` at ${result.fxRate}` : ''}.
          </p>
        )}
        {result.id != null && <p>Reference {result.id}</p>}
      </div>
    );
  }

  return (
    <div className='space-y-4' data-testid='fx-transfer-panel'>
      <p className='text-sm text-ink/70'>
        {from.currency} to {to.currency}: these accounts hold different
        currencies, so the transfer needs an exchange rate quote.
      </p>

      {tooPrecise && (
        <p
          role='alert'
          className='rounded-lg border border-red-200 bg-red-50 p-3 text-sm text-red-800'
        >
          {from.currency} amounts can have at most{' '}
          {currencyDecimals(from.currency)} decimal places.
        </p>
      )}

      {failure && (
        <p
          role='alert'
          className='rounded-lg border border-red-200 bg-red-50 p-3 text-sm text-red-800'
        >
          {failure.message}
        </p>
      )}

      {active && !expired && (
        <dl
          className='grid grid-cols-2 gap-3 rounded-2xl border border-line bg-surface p-4 text-sm text-ink'
          aria-label='Exchange rate quote'
        >
          <div>
            <dt className='text-ink/70'>Rate</dt>
            <dd className='font-semibold'>
              1 {active.quote.sourceCurrency} = {active.quote.rate}{' '}
              {active.quote.targetCurrency}
            </dd>
          </div>
          <div>
            <dt className='text-ink/70'>They receive</dt>
            <dd className='text-lg font-bold'>
              {active.quote.targetAmount
                ? money(active.quote.targetAmount, active.quote.targetCurrency)
                : 'n/a'}
            </dd>
          </div>
          <div>
            <dt className='text-ink/70'>You send</dt>
            <dd className='font-semibold'>{money(amount, from.currency)}</dd>
          </div>
          <div>
            <dt className='text-ink/70'>Quote expires in</dt>
            <dd className='font-semibold' aria-live='off'>
              {secondsLeft}s
            </dd>
          </div>
        </dl>
      )}

      {active && expired && (
        <p
          role='alert'
          className='rounded-lg border border-line bg-[#f6f1e6] p-3 text-sm text-ink'
        >
          This quote has expired. Get a new quote to continue.
        </p>
      )}

      <div className='flex justify-end space-x-3'>
        {active && !expired ? (
          <Button
            type='button'
            variant='primary'
            onClick={confirm}
            disabled={disabled || busy !== null}
          >
            {busy === 'sending' ? 'Sending...' : 'Confirm and send'}
          </Button>
        ) : (
          <Button
            type='button'
            variant='primary'
            onClick={getQuote}
            disabled={disabled || !validAmount || busy !== null}
          >
            {busy === 'quoting'
              ? 'Getting quote...'
              : active || failure?.requote
                ? 'Get a new quote'
                : 'Get quote'}
          </Button>
        )}
      </div>
    </div>
  );
};

export default FxTransferPanel;
