'use client';

import React, { useState } from 'react';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import Button from '@/components/ui/Button';
import Input from '@/components/ui/Input';
import PageHeader from '@/components/ui/PageHeader';
import { Alert } from '@/components/ui/Feedback';
import { CreditCardsAPI, LIMITS } from '@/lib/api/credit-cards';
import { formatMoney } from '@/lib/format';

const money = /^\d{1,9}(\.\d{1,2})?$/;

type Errors = Partial<Record<'limit' | 'income' | 'expenses', string>>;

const CreditCardApplicationPage: React.FC = () => {
  const router = useRouter();
  const [limit, setLimit] = useState('');
  const [income, setIncome] = useState('');
  const [expenses, setExpenses] = useState('');
  const [errors, setErrors] = useState<Errors>({});
  const [failure, setFailure] = useState('');
  const [declined, setDeclined] = useState<number>();
  const [sending, setSending] = useState(false);

  async function submit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const requested = Number(limit);
    const invalid: Errors = {};
    if (
      !/^\d+$/.test(limit) ||
      requested < LIMITS.min ||
      requested > LIMITS.max ||
      requested % 100 !== 0
    )
      invalid.limit = `Enter a whole hundred between ${formatMoney(LIMITS.min)} and ${formatMoney(LIMITS.max)}.`;
    if (!money.test(income)) invalid.income = 'Enter your monthly income.';
    if (!money.test(expenses))
      invalid.expenses = 'Enter your monthly expenses.';
    setErrors(invalid);
    setFailure('');
    setDeclined(undefined);
    if (Object.keys(invalid).length) return;

    setSending(true);
    try {
      const decision = await CreditCardsAPI.apply({
        requestedLimit: requested,
        monthlyIncome: Number(income),
        monthlyExpenses: Number(expenses),
      });
      if (decision.approved && decision.account) {
        router.push(`/accounts/${decision.account.id}`);
        return;
      }
      setDeclined(decision.maximumLimit);
    } catch (error) {
      setFailure((error as Error).message);
    }
    setSending(false);
  }

  return (
    <ProtectedRoute requireAuth={true}>
      <AuthenticatedLayout>
        <div className='mx-auto max-w-lg'>
          <PageHeader
            eyebrow='Accounts'
            title='Apply for a credit card'
            description='19.99% a year on purchases, no annual fee, and no interest while you pay each statement in full.'
          />
          <form
            onSubmit={submit}
            noValidate
            className='space-y-5 rounded-3xl border border-line bg-surface p-6'
          >
            {failure && <Alert>{failure}</Alert>}
            {declined !== undefined && (
              <Alert tone='info' title="We can't offer you that limit">
                {declined >= LIMITS.min
                  ? `With this income and these expenses, the most we can offer is ${formatMoney(declined)}. You can change the limit and apply again.`
                  : 'With this income and these expenses, a credit card could be hard to repay, so we can’t offer one right now.'}
              </Alert>
            )}
            <Input
              label='Credit limit you would like'
              inputMode='numeric'
              placeholder='3000'
              value={limit}
              onChange={event => setLimit(event.target.value.trim())}
              helperText={`${formatMoney(LIMITS.min)} to ${formatMoney(LIMITS.max)}, in hundreds.`}
              error={errors.limit}
            />
            <Input
              label='Monthly income after tax'
              inputMode='decimal'
              value={income}
              onChange={event => setIncome(event.target.value.trim())}
              error={errors.income}
            />
            <Input
              label='Monthly expenses'
              inputMode='decimal'
              value={expenses}
              onChange={event => setExpenses(event.target.value.trim())}
              helperText='Living costs, rent or home loan, and repayments on other debts.'
              error={errors.expenses}
            />
            <p className='text-sm text-ink/70'>
              We check that you could repay the whole limit within three years.
              We don&apos;t keep your income or expenses.
            </p>
            <div className='flex flex-wrap gap-3 pt-2'>
              <Button type='submit' isLoading={sending}>
                Apply
              </Button>
              <Link
                href='/accounts'
                className='inline-flex items-center justify-center rounded-full border border-line bg-surface px-4 py-2 text-base font-medium text-ink hover:bg-[#f6f1e6] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
              >
                Cancel
              </Link>
            </div>
          </form>
        </div>
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
};

export default CreditCardApplicationPage;
