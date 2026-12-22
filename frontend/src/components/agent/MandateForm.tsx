'use client';

import { FormEvent, useState } from 'react';
import Button from '@/components/ui/Button';
import type { Account } from '@/lib/api/accounts';
import { isCreditCard } from '@/lib/format';
import {
  validateMandate,
  type MandateCreateBody,
  type MandateErrors,
  type MandateFormValues,
} from '@/lib/mandate-validation';

const inputClass =
  'mt-1 block w-full rounded-xl border border-line bg-surface p-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass';

const empty: MandateFormValues = {
  fromAccountId: '',
  payeeAccountIds: '',
  currency: '',
  maxAmountPerPayment: '',
  maxTotalAmount: '',
  maxUses: '10',
  stepUpThreshold: '',
  validUntil: '',
  purpose: '',
};

function Field({
  id,
  label,
  error,
  hint,
  children,
}: {
  id: string;
  label: string;
  error?: string;
  hint?: string;
  children: React.ReactNode;
}) {
  return (
    <div>
      <label htmlFor={id} className='block text-sm font-medium text-ink'>
        {label}
      </label>
      {children}
      {hint && !error && <p className='mt-1 text-xs text-ink/60'>{hint}</p>}
      {error && (
        <p
          id={`${id}-error`}
          role='alert'
          className='mt-1 text-sm text-red-700'
        >
          {error}
        </p>
      )}
    </div>
  );
}

export default function MandateForm({
  accounts,
  onCreate,
}: {
  accounts: Account[];
  onCreate: (body: MandateCreateBody) => Promise<void>;
}) {
  const [values, setValues] = useState<MandateFormValues>(empty);
  const [errors, setErrors] = useState<MandateErrors>({});
  const [serverError, setServerError] = useState('');
  const [busy, setBusy] = useState(false);

  const set = (key: keyof MandateFormValues, value: string) =>
    setValues(current => ({ ...current, [key]: value }));

  function chooseAccount(id: string) {
    const account = accounts.find(item => String(item.id) === id);
    setValues(current => ({
      ...current,
      fromAccountId: id,
      currency: account?.currency ?? current.currency,
    }));
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    const result = validateMandate(values);
    setErrors(result.errors);
    setServerError('');
    if (!result.body) return;
    setBusy(true);
    try {
      await onCreate(result.body);
      setValues(empty);
    } catch (failure) {
      setServerError(
        failure instanceof Error
          ? failure.message
          : 'Could not create the mandate.',
      );
    } finally {
      setBusy(false);
    }
  }

  const invalid = (key: keyof MandateFormValues) =>
    errors[key] ? true : undefined;

  return (
    <form
      noValidate
      onSubmit={submit}
      className='space-y-4 rounded-3xl border border-line bg-surface p-5'
      aria-label='Create mandate'
    >
      <h2 className='text-lg font-semibold text-ink'>New mandate</h2>
      <Field id='m-from' label='Pay from account' error={errors.fromAccountId}>
        <select
          id='m-from'
          className={inputClass}
          value={values.fromAccountId}
          aria-invalid={invalid('fromAccountId')}
          onChange={event => chooseAccount(event.target.value)}
        >
          <option value=''>Select an account</option>
          {accounts
            .filter(account => !isCreditCard(account))
            .map(account => (
              <option key={account.id} value={account.id}>
                {account.accountType} · ending {account.accountNumber.slice(-4)}{' '}
                · {account.currency}
              </option>
            ))}
        </select>
      </Field>
      <Field
        id='m-payees'
        label='Payee account IDs'
        hint='Up to 20 account IDs, separated by commas or spaces.'
        error={errors.payeeAccountIds}
      >
        <input
          id='m-payees'
          className={inputClass}
          value={values.payeeAccountIds}
          aria-invalid={invalid('payeeAccountIds')}
          onChange={event => set('payeeAccountIds', event.target.value)}
        />
      </Field>
      <div className='grid gap-4 sm:grid-cols-3'>
        <Field id='m-currency' label='Currency' error={errors.currency}>
          <input
            id='m-currency'
            className={inputClass}
            maxLength={3}
            value={values.currency}
            aria-invalid={invalid('currency')}
            onChange={event =>
              set('currency', event.target.value.toUpperCase())
            }
          />
        </Field>
        <Field
          id='m-per'
          label='Per-payment cap'
          error={errors.maxAmountPerPayment}
        >
          <input
            id='m-per'
            className={inputClass}
            inputMode='decimal'
            value={values.maxAmountPerPayment}
            aria-invalid={invalid('maxAmountPerPayment')}
            onChange={event => set('maxAmountPerPayment', event.target.value)}
          />
        </Field>
        <Field id='m-total' label='Total cap' error={errors.maxTotalAmount}>
          <input
            id='m-total'
            className={inputClass}
            inputMode='decimal'
            value={values.maxTotalAmount}
            aria-invalid={invalid('maxTotalAmount')}
            onChange={event => set('maxTotalAmount', event.target.value)}
          />
        </Field>
      </div>
      <div className='grid gap-4 sm:grid-cols-2'>
        <Field id='m-uses' label='Max uses' error={errors.maxUses}>
          <input
            id='m-uses'
            className={inputClass}
            inputMode='numeric'
            value={values.maxUses}
            aria-invalid={invalid('maxUses')}
            onChange={event => set('maxUses', event.target.value)}
          />
        </Field>
        <Field
          id='m-step'
          label='Ask me above (optional)'
          hint='Payments above this amount wait for your approval. Leave blank to never ask.'
          error={errors.stepUpThreshold}
        >
          <input
            id='m-step'
            className={inputClass}
            inputMode='decimal'
            value={values.stepUpThreshold}
            aria-invalid={invalid('stepUpThreshold')}
            onChange={event => set('stepUpThreshold', event.target.value)}
          />
        </Field>
      </div>
      <Field
        id='m-until'
        label='Valid until'
        hint='At most 366 days from now.'
        error={errors.validUntil}
      >
        <input
          id='m-until'
          type='datetime-local'
          className={inputClass}
          value={values.validUntil}
          aria-invalid={invalid('validUntil')}
          onChange={event => set('validUntil', event.target.value)}
        />
      </Field>
      <Field id='m-purpose' label='Purpose' error={errors.purpose}>
        <input
          id='m-purpose'
          className={inputClass}
          maxLength={200}
          value={values.purpose}
          aria-invalid={invalid('purpose')}
          onChange={event => set('purpose', event.target.value)}
        />
      </Field>
      {serverError && (
        <p role='alert' className='text-sm text-red-700'>
          {serverError}
        </p>
      )}
      <Button type='submit' disabled={busy}>
        Create mandate
      </Button>
    </form>
  );
}
