'use client';

import { FormEvent, useState } from 'react';
import Button from '@/components/ui/Button';
import Input from '@/components/ui/Input';
import { Alert } from '@/components/ui/Feedback';
import { BankingError } from '@/lib/api/banking-request';
import {
  PayeesAPI,
  railLabels,
  type Payee,
  type PayeeCreateRequest,
} from '@/lib/api/payees';

type Rail = Payee['rail'];
type FieldName = Exclude<keyof PayeeCreateRequest, 'rail'>;
type Field = {
  name: FieldName;
  label: string;
  helperText?: string;
  placeholder?: string;
  inputMode?: 'numeric' | 'email' | 'text';
  maxLength?: number;
};

const nameField: Field = {
  name: 'name',
  label: 'Name',
  placeholder: 'Who are you paying?',
  maxLength: 80,
};

const fields: Record<Rail, Field[]> = {
  ACCOUNT: [
    { ...nameField, label: 'Account name' },
    {
      name: 'bsb',
      label: 'BSB',
      placeholder: '000-000',
      inputMode: 'numeric',
      maxLength: 7,
    },
    {
      name: 'accountNumber',
      label: 'Account number',
      placeholder: '5 to 9 digits',
      inputMode: 'numeric',
      maxLength: 11,
    },
  ],
  PAYID: [
    nameField,
    {
      name: 'payId',
      label: 'PayID',
      helperText: 'Their mobile number, email address or ABN.',
      placeholder: '0400 000 000',
      maxLength: 254,
    },
  ],
  BPAY: [
    {
      name: 'billerCode',
      label: 'Biller code',
      helperText: 'Printed next to the BPAY logo on your bill.',
      inputMode: 'numeric',
      maxLength: 10,
    },
    {
      name: 'crn',
      label: 'Reference number (CRN)',
      helperText: 'Your customer reference number, also on the bill.',
      inputMode: 'numeric',
      maxLength: 24,
    },
  ],
};

const rails: Rail[] = ['ACCOUNT', 'PAYID', 'BPAY'];

/** Adds someone to the address book, by whichever Australian payment address the customer has. */
export default function AddPayee({
  onAdded,
  onCancel,
}: {
  onAdded: (payee: Payee) => void;
  onCancel?: () => void;
}) {
  const [rail, setRail] = useState<Rail>('ACCOUNT');
  const [values, setValues] = useState<Partial<Record<FieldName, string>>>({});
  const [biller, setBiller] = useState<string>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<{ message: string; field?: string }>();

  function choose(next: Rail) {
    setRail(next);
    setError(undefined);
  }

  function change(name: FieldName, value: string) {
    setValues(current => ({ ...current, [name]: value }));
    if (error?.field === name) setError(undefined);
    if (name === 'billerCode') setBiller(undefined);
  }

  // Names the biller as soon as its code is typed, so the customer can check it before saving.
  async function lookUpBiller() {
    const code = (values.billerCode ?? '').replace(/\s/g, '');
    if (!/^[0-9]{3,10}$/.test(code)) return;
    try {
      const found = await PayeesAPI.biller(code);
      setBiller(found.name);
    } catch (failure) {
      if (failure instanceof BankingError && failure.status === 404)
        setError({
          field: 'billerCode',
          message: 'We don’t recognise this biller code.',
        });
    }
  }

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setError(undefined);
    setSaving(true);
    try {
      const request: PayeeCreateRequest = { rail };
      for (const field of fields[rail])
        request[field.name] = (values[field.name] ?? '').trim();
      onAdded(await PayeesAPI.create(request));
    } catch (failure) {
      const refusal = failure as BankingError;
      setError({
        message: refusal.message,
        field:
          refusal.code === 'BILLER_NOT_FOUND' ? 'billerCode' : refusal.field,
      });
    } finally {
      setSaving(false);
    }
  }

  const shown = fields[rail];
  const fieldError = shown.some(field => field.name === error?.field);

  return (
    <form
      onSubmit={save}
      className='space-y-5 rounded-3xl border border-line bg-surface p-5 sm:p-6'
      aria-labelledby='add-payee-heading'
    >
      <h2 id='add-payee-heading' className='text-lg font-semibold text-ink'>
        Add a payee
      </h2>
      <fieldset>
        <legend className='sr-only'>Pay with</legend>
        <div className='grid grid-cols-3 gap-1 rounded-2xl bg-[#f1ead9] p-1'>
          {rails.map(option => (
            <label
              key={option}
              className={`cursor-pointer rounded-xl px-2 py-2 text-center text-sm font-medium has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-brass ${
                rail === option
                  ? 'bg-surface text-ink shadow-sm'
                  : 'text-ink/70 hover:text-ink'
              }`}
            >
              <input
                type='radio'
                name='rail'
                className='sr-only'
                checked={rail === option}
                onChange={() => choose(option)}
              />
              {railLabels[option]}
            </label>
          ))}
        </div>
      </fieldset>

      {error && !fieldError && <Alert>{error.message}</Alert>}

      {shown.map(({ name, ...field }) => (
        <div key={name}>
          <Input
            {...field}
            name={name}
            value={values[name] ?? ''}
            onChange={event => change(name, event.target.value)}
            onBlur={name === 'billerCode' ? lookUpBiller : undefined}
            error={error?.field === name ? error.message : undefined}
            aria-invalid={error?.field === name}
            autoComplete='off'
            required
          />
          {name === 'billerCode' && biller && (
            <p role='status' className='mt-1 text-sm font-medium text-ink'>
              {biller}
            </p>
          )}
        </div>
      ))}

      {rail !== 'BPAY' && (
        <p className='text-sm text-ink/70'>
          We can&apos;t check that the name matches the account. Confirm the
          details with the person you&apos;re paying, using contact details you
          already trust.
        </p>
      )}

      <div className='flex flex-wrap gap-3'>
        <Button type='submit' isLoading={saving}>
          Save and continue
        </Button>
        {onCancel && (
          <Button type='button' variant='outline' onClick={onCancel}>
            Cancel
          </Button>
        )}
      </div>
    </form>
  );
}
