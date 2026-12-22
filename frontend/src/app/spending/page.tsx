'use client';

import { useEffect, useState } from 'react';
import Link from 'next/link';
import { ChartPie, ChevronLeft, ChevronRight } from 'lucide-react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import PageHeader from '@/components/ui/PageHeader';
import { Alert, EmptyState, LoadingPanel } from '@/components/ui/Feedback';
import {
  TransactionsAPI,
  type CategorySpending,
  type SpendingBucket,
} from '@/lib/api/transactions';
import { categoryLabels } from '@/lib/activity';
import { DEFAULT_CURRENCY, formatMoney, LOCALE } from '@/lib/format';

/** The service works in UTC calendar days, so months are built in UTC too. */
function monthStart(offset: number, now = new Date()) {
  return new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth() + offset));
}

const isoDate = (date: Date) => date.toISOString().slice(0, 10);

function totalOf(buckets: SpendingBucket[]) {
  // Added in cents so the total matches the lines exactly.
  const cents = buckets.reduce(
    (sum, bucket) => sum + Math.round(Number(bucket.total) * 100),
    0,
  );
  return cents / 100;
}

function currenciesOf(data: CategorySpending) {
  const found = new Set(
    [...data.spending, ...data.income].map(bucket => bucket.currency),
  );
  return [...found].sort((a, b) =>
    a === DEFAULT_CURRENCY
      ? -1
      : b === DEFAULT_CURRENCY
        ? 1
        : a.localeCompare(b),
  );
}

function CurrencySection({
  currency,
  data,
}: {
  currency: string;
  data: CategorySpending;
}) {
  const spending = data.spending
    .filter(bucket => bucket.currency === currency)
    .sort((a, b) => Number(b.total) - Number(a.total));
  const income = data.income.filter(bucket => bucket.currency === currency);
  const spent = totalOf(spending);
  const largest = Number(spending[0]?.total ?? 0);

  return (
    <section
      aria-label={`${currency} spending`}
      className='rounded-3xl border border-line bg-surface p-5 sm:p-6'
    >
      <dl className='flex flex-wrap gap-x-12 gap-y-4'>
        <div>
          <dt className='text-sm text-ink/65'>Money out</dt>
          <dd className='money mt-1 text-3xl font-semibold tracking-tight text-ink'>
            {formatMoney(spent, currency)}
          </dd>
        </div>
        <div>
          <dt className='text-sm text-ink/65'>Money in</dt>
          <dd className='money mt-1 text-3xl font-semibold tracking-tight text-emerald-700'>
            {formatMoney(totalOf(income), currency)}
          </dd>
        </div>
      </dl>
      {spending.length > 0 ? (
        <ul className='mt-6 space-y-4' aria-label='Spending by category'>
          {spending.map(bucket => (
            <li key={bucket.category}>
              <div className='flex items-baseline justify-between gap-4 text-sm'>
                <span className='font-medium text-ink'>
                  {categoryLabels[bucket.category] ?? 'Other'}
                  <span className='ml-2 font-normal text-ink/65'>
                    {bucket.count} {bucket.count === 1 ? 'payment' : 'payments'}
                  </span>
                </span>
                <span className='money font-semibold text-ink'>
                  {formatMoney(Number(bucket.total), currency)}
                </span>
              </div>
              <div className='mt-1.5 h-2 rounded-full bg-[#f1ead9]' aria-hidden>
                <div
                  className='h-2 rounded-full bg-ink'
                  style={{
                    width: `${Math.max(1, (Number(bucket.total) / largest) * 100)}%`,
                  }}
                />
              </div>
            </li>
          ))}
        </ul>
      ) : (
        <p className='mt-6 text-sm text-ink/70'>No spending this month.</p>
      )}
    </section>
  );
}

export default function SpendingPage() {
  return (
    <ProtectedRoute>
      <AuthenticatedLayout>
        <Spending />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}

function Spending() {
  const [offset, setOffset] = useState(0);
  const [loaded, setLoaded] = useState<{
    offset: number;
    data?: CategorySpending;
    error?: string;
  }>();
  const start = monthStart(offset);
  const month = start.toLocaleDateString(LOCALE, {
    month: 'long',
    year: 'numeric',
    timeZone: 'UTC',
  });

  useEffect(() => {
    let active = true;
    TransactionsAPI.getSpending(
      isoDate(monthStart(offset)),
      isoDate(monthStart(offset + 1)),
    ).then(
      data => {
        if (active) setLoaded({ offset, data });
      },
      (failure: Error) => {
        if (active) setLoaded({ offset, error: failure.message });
      },
    );
    return () => {
      active = false;
    };
  }, [offset]);

  const current = loaded?.offset === offset ? loaded : undefined;
  const currencies = current?.data ? currenciesOf(current.data) : [];
  const stepClass =
    'inline-flex h-9 w-9 items-center justify-center rounded-full border border-line bg-surface text-ink hover:bg-[#f6f1e6] disabled:cursor-not-allowed disabled:opacity-40 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass';

  return (
    <div className='mx-auto max-w-3xl'>
      <PageHeader
        eyebrow='Spending'
        title='Where your money goes'
        description='Payments and withdrawals by category. Transfers between your own accounts are left out.'
      />
      <div className='mb-4 flex items-center justify-between'>
        <button
          type='button'
          aria-label='Previous month'
          className={stepClass}
          disabled={offset <= -12}
          onClick={() => setOffset(value => value - 1)}
        >
          <ChevronLeft className='h-4 w-4' aria-hidden='true' />
        </button>
        <h2 className='text-lg font-semibold text-ink' aria-live='polite'>
          {month}
        </h2>
        <button
          type='button'
          aria-label='Next month'
          className={stepClass}
          disabled={offset === 0}
          onClick={() => setOffset(value => value + 1)}
        >
          <ChevronRight className='h-4 w-4' aria-hidden='true' />
        </button>
      </div>

      {!current ? (
        <LoadingPanel label='Loading your spending' rows={4} />
      ) : current.error ? (
        <Alert>{current.error}</Alert>
      ) : currencies.length === 0 ? (
        <EmptyState
          title={`Nothing in ${month}`}
          icon={<ChartPie className='h-5 w-5' aria-hidden='true' />}
        >
          Completed payments, withdrawals and deposits show up here.
        </EmptyState>
      ) : (
        <div className='space-y-6'>
          {currencies.map(currency => (
            <CurrencySection
              key={currency}
              currency={currency}
              data={current.data!}
            />
          ))}
        </div>
      )}

      <p className='mt-6 text-sm text-ink/70'>
        Something in the wrong category?{' '}
        <Link
          href='/transactions'
          className='font-medium text-brass hover:text-ink'
        >
          Change it in your activity
        </Link>
      </p>
    </div>
  );
}
