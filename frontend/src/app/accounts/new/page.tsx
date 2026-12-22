'use client';

import React, { useEffect, useState } from 'react';
import { useForm, useWatch } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { useRouter } from 'next/navigation';
import Link from 'next/link';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import Button from '@/components/ui/Button';
import Input from '@/components/ui/Input';
import PageHeader from '@/components/ui/PageHeader';
import { AccountsAPI, type AccountProduct } from '@/lib/api/accounts';
import { createAccountSchema } from '@/lib/utils/validation';
import { formatMoney, productName } from '@/lib/format';

const accountTypes = ['CHECKING', 'SAVINGS', 'CREDIT', 'INVESTMENT'] as const;

/** "2.50% a year" from the decimal fraction the service sends. */
function formatRate(rate: string) {
  return `${(Number(rate) * 100).toFixed(2)}% a year`;
}

function ProductTerms({ product }: { product: AccountProduct }) {
  const earnsInterest = Number(product.annualInterestRate) > 0;
  return (
    <div className='rounded-2xl bg-[#f6f1e6] p-4 text-sm' aria-live='polite'>
      <p className='text-ink/80'>{product.summary}</p>
      <dl className='mt-3 grid grid-cols-2 gap-4'>
        <div>
          <dt className='text-xs text-ink/65'>Interest rate</dt>
          <dd className='mt-0.5 font-semibold text-ink'>
            {earnsInterest ? formatRate(product.annualInterestRate) : 'None'}
          </dd>
          {earnsInterest && (
            <dd className='text-xs text-ink/65'>
              Worked out daily, paid monthly
            </dd>
          )}
        </div>
        <div>
          <dt className='text-xs text-ink/65'>Monthly fee</dt>
          <dd className='mt-0.5 font-semibold text-ink'>
            {Number(product.monthlyFee) > 0
              ? formatMoney(Number(product.monthlyFee))
              : 'None'}
          </dd>
        </div>
      </dl>
    </div>
  );
}

const CreateAccountPage: React.FC = () => {
  const router = useRouter();
  const [submitError, setSubmitError] = useState<string | null>(null);
  const {
    register,
    handleSubmit,
    control,
    formState: { errors, isSubmitting },
  } = useForm({
    resolver: zodResolver(createAccountSchema),
    defaultValues: {
      accountType: 'CHECKING',
      currency: 'AUD',
    },
  });

  const accountType = useWatch({ control, name: 'accountType' });
  const [products, setProducts] = useState<AccountProduct[]>([]);
  const [productsError, setProductsError] = useState('');
  const product = products.find(item => item.code === accountType);

  useEffect(() => {
    let active = true;
    AccountsAPI.getProducts().then(
      list => {
        if (active) setProducts(list);
      },
      (failure: Error) => {
        if (active) setProductsError(failure.message);
      },
    );
    return () => {
      active = false;
    };
  }, []);

  const onSubmit = async (data: {
    accountType: 'CHECKING' | 'SAVINGS' | 'CREDIT' | 'INVESTMENT';
    currency: string;
    initialBalance?: number;
  }) => {
    setSubmitError(null);
    const response = await AccountsAPI.createAccount({
      accountType: data.accountType,
      currency: data.currency,
      ...(data.initialBalance === undefined
        ? {}
        : { initialBalance: data.initialBalance }),
    });

    if (response.success && response.data) {
      router.push(`/accounts/${response.data.id}`);
      return;
    }

    setSubmitError(response.message || 'The account could not be created.');
  };

  return (
    <ProtectedRoute requireAuth={true}>
      <AuthenticatedLayout>
        <div className='mx-auto max-w-lg'>
          <PageHeader
            eyebrow='Accounts'
            title='Open an account'
            description='Most customers start with an everyday account in Australian dollars. It opens straight away.'
          />

          <form
            onSubmit={handleSubmit(onSubmit)}
            className='space-y-5 rounded-3xl border border-line bg-surface p-6'
            noValidate
          >
            {submitError && (
              <p
                role='alert'
                className='rounded-2xl border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800'
              >
                {submitError}
              </p>
            )}

            <div className='space-y-1'>
              <label
                htmlFor='accountType'
                className='block text-sm font-medium text-ink'
              >
                Account type
              </label>
              <select
                id='accountType'
                className='block w-full rounded-xl border border-line bg-surface px-3 py-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
                {...register('accountType')}
              >
                {accountTypes.map(type => (
                  <option key={type} value={type}>
                    {productName(type)}
                  </option>
                ))}
              </select>
              {errors.accountType && (
                <p className='text-sm text-red-600'>
                  {errors.accountType.message}
                </p>
              )}
            </div>

            {product && <ProductTerms product={product} />}
            {accountType === 'CREDIT' && (
              <Link
                href='/accounts/credit-card'
                className='inline-block text-sm font-medium text-brass hover:text-ink'
              >
                Apply for a credit card
              </Link>
            )}
            {productsError && (
              <p className='text-sm text-ink/70'>{productsError}</p>
            )}

            <Input
              id='initialBalance'
              label='Opening balance'
              type='number'
              step='0.01'
              min='0'
              placeholder='0.00'
              helperText='Optional, up to $10,000. Leave blank to open the account at zero.'
              error={errors.initialBalance?.message}
              {...register('initialBalance', {
                setValueAs: (value: string) =>
                  value === '' || value == null ? undefined : Number(value),
              })}
            />

            <Input
              id='currency'
              label='Currency'
              maxLength={3}
              autoCapitalize='characters'
              helperText='Three-letter code, AUD by default. You can only pay people and bills from AUD accounts.'
              error={errors.currency?.message}
              {...register('currency', {
                setValueAs: (value: string) => (value ?? '').toUpperCase(),
              })}
            />

            <div className='flex flex-wrap gap-3 pt-2'>
              <Button type='submit' isLoading={isSubmitting}>
                {isSubmitting ? 'Opening account' : 'Open account'}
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

export default CreateAccountPage;
