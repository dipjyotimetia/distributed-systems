'use client';

import React, { useEffect, useState } from 'react';
import Link from 'next/link';
import Money from '@/components/ui/Money';
import { Alert, LoadingPanel } from '@/components/ui/Feedback';
import { AccountsAPI, type Account } from '@/lib/api/accounts';
import {
  CreditCardsAPI,
  type CreditCard,
  type CreditCardActivity,
  type CreditCardStatement,
} from '@/lib/api/credit-cards';
import {
  accountName,
  formatCalendarDate,
  formatDate,
  formatMoney,
  isCreditCard,
} from '@/lib/format';

/** How many purchases and repayments to list before the customer asks for more. */
const FIRST = 10;

function activityText(item: CreditCardActivity) {
  if (item.description) return item.description;
  if (item.source === 'REVERSAL')
    return item.amount > 0 ? 'Refund' : 'Reversal';
  return item.amount > 0 ? 'Repayment' : 'Card purchase';
}

/** One sentence on where the last statement stands. */
function standing(statement: CreditCardStatement) {
  if (statement.closingBalance === 0) return 'Nothing to pay.';
  if (statement.remaining === 0) return 'Paid in full. Thank you.';
  if (statement.outcome === 'MISSED')
    return 'The minimum repayment was missed, so a late fee was added.';
  if (statement.outcome === 'MINIMUM')
    return 'The due date has passed and part of this statement is unpaid.';
  return statement.minimumRemaining === 0
    ? 'Your minimum is covered. Pay the rest by the due date to avoid interest.'
    : 'Pay the full amount by the due date to avoid interest.';
}

function RepayLink({
  from,
  card,
  label,
  amount,
}: {
  from: Account;
  card: number;
  label: string;
  amount?: number;
}) {
  const query = new URLSearchParams({ to: String(card) });
  if (amount) query.set('amount', amount.toFixed(2));
  return (
    <Link
      href={`/accounts/${from.id}/transfer?${query}`}
      className='flex items-center justify-between gap-3 rounded-2xl border border-line px-4 py-3 text-sm font-medium text-ink hover:bg-[#f6f1e6] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
    >
      {label}
      {amount ? <Money amount={amount} className='font-semibold' /> : null}
    </Link>
  );
}

/** Repayments, the last statement and what was bought. Shown on a credit card's account page. */
const CreditCardPanel: React.FC<{ accountId: number }> = ({ accountId }) => {
  const [card, setCard] = useState<CreditCard>();
  const [payFrom, setPayFrom] = useState<Account>();
  const [error, setError] = useState('');
  const [showAll, setShowAll] = useState(false);

  useEffect(() => {
    let active = true;
    CreditCardsAPI.get(accountId).then(
      loaded => {
        if (active) setCard(loaded);
      },
      (failure: Error) => {
        if (active) setError(failure.message);
      },
    );
    void AccountsAPI.getAccounts().then(response => {
      if (!active || !response.success || !response.data) return;
      const usable = response.data.filter(
        account =>
          account.status === 'ACTIVE' &&
          account.currency === 'AUD' &&
          !isCreditCard(account),
      );
      setPayFrom(
        usable.find(account => account.accountType === 'CHECKING') ?? usable[0],
      );
    });
    return () => {
      active = false;
    };
  }, [accountId]);

  if (error) return <Alert>{error}</Alert>;
  if (!card) return <LoadingPanel label='Loading your credit card' rows={4} />;

  const statement = card.statement;
  const rate = `${(card.annualRate * 100).toFixed(2)}%`;
  return (
    <div className='space-y-6'>
      <section
        aria-labelledby='repay-heading'
        className='rounded-3xl border border-line bg-surface p-5'
      >
        <h2 id='repay-heading' className='text-base font-semibold text-ink'>
          Repayments
        </h2>
        {statement ? (
          <>
            <p className='mt-1 text-sm text-ink/70'>{standing(statement)}</p>
            <dl className='mt-4 grid grid-cols-2 gap-4 text-sm sm:grid-cols-4'>
              <div>
                <dt className='text-xs text-ink/65'>
                  Statement {formatCalendarDate(statement.statementDate)}
                </dt>
                <dd className='mt-0.5'>
                  <Money
                    amount={statement.closingBalance}
                    className='font-semibold'
                  />
                </dd>
              </div>
              <div>
                <dt className='text-xs text-ink/65'>Minimum repayment</dt>
                <dd className='mt-0.5'>
                  <Money
                    amount={statement.minimumDue}
                    className='font-semibold'
                  />
                </dd>
              </div>
              <div>
                <dt className='text-xs text-ink/65'>Paid since</dt>
                <dd className='mt-0.5'>
                  <Money amount={statement.paid} className='font-semibold' />
                </dd>
              </div>
              <div>
                <dt className='text-xs text-ink/65'>Due date</dt>
                <dd className='mt-0.5 font-semibold text-ink'>
                  {formatCalendarDate(statement.dueDate)}
                </dd>
              </div>
            </dl>
          </>
        ) : (
          <p className='mt-1 text-sm text-ink/70'>
            Your first statement arrives at the end of the month.
          </p>
        )}

        {card.owing > 0 && payFrom && (
          <div className='mt-4 space-y-2'>
            {statement && statement.minimumRemaining > 0 && (
              <RepayLink
                from={payFrom}
                card={accountId}
                label='Pay the minimum'
                amount={statement.minimumRemaining}
              />
            )}
            {statement &&
              statement.remaining > 0 &&
              statement.remaining < card.owing && (
                <RepayLink
                  from={payFrom}
                  card={accountId}
                  label='Pay the statement balance'
                  amount={statement.remaining}
                />
              )}
            <RepayLink
              from={payFrom}
              card={accountId}
              label='Pay everything you owe'
              amount={card.owing}
            />
            <RepayLink
              from={payFrom}
              card={accountId}
              label='Pay another amount'
            />
            <p className='text-xs text-ink/65'>
              From your {accountName(payFrom)}.
            </p>
          </div>
        )}
        {card.owing > 0 && !payFrom && (
          <p className='mt-4 text-sm text-ink/70'>
            Open an everyday account to repay your card from this app.
          </p>
        )}

        <p className='mt-4 border-t border-line pt-4 text-sm text-ink/70'>
          {card.chargingInterest
            ? `You are being charged ${rate} a year on what you owe, ${formatMoney(card.interestToDate)} so far this month. It stops once a statement is paid in full.`
            : `The purchase rate is ${rate} a year. You pay no interest while you pay each statement in full by its due date.`}{' '}
          Missing the minimum repayment costs {formatMoney(card.lateFee)}.
        </p>
      </section>

      <section
        aria-labelledby='card-activity-heading'
        className='rounded-3xl border border-line bg-surface p-5'
      >
        <div className='flex items-center justify-between'>
          <h2
            id='card-activity-heading'
            className='text-base font-semibold text-ink'
          >
            Purchases and repayments
          </h2>
          <Link
            href='/cards'
            className='text-sm font-medium text-brass hover:text-ink'
          >
            Manage cards
          </Link>
        </div>
        {card.activity.length === 0 ? (
          <p className='py-6 text-sm text-ink/70'>
            Nothing yet. Get a virtual card for this account under Cards, then
            use it to shop online.
          </p>
        ) : (
          <ul className='mt-2 divide-y divide-line'>
            {(showAll ? card.activity : card.activity.slice(0, FIRST)).map(
              item => (
                <li
                  key={item.id}
                  className='flex items-center justify-between gap-4 py-3 text-sm'
                >
                  <div className='min-w-0'>
                    <p className='truncate font-medium text-ink'>
                      {activityText(item)}
                    </p>
                    <p className='text-xs text-ink/65'>
                      {formatDate(item.postedAt)}
                    </p>
                  </div>
                  <Money
                    amount={item.amount}
                    signed={item.amount > 0 ? 'credit' : 'debit'}
                    className='font-semibold'
                  />
                </li>
              ),
            )}
          </ul>
        )}
        {!showAll && card.activity.length > FIRST && (
          <button
            type='button'
            onClick={() => setShowAll(true)}
            className='mt-3 block w-full rounded-2xl bg-[#f6f1e6] px-4 py-3 text-center text-sm font-medium text-brass hover:text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
          >
            Show {card.activity.length - FIRST} more
          </button>
        )}
      </section>
    </div>
  );
};

export default CreditCardPanel;
