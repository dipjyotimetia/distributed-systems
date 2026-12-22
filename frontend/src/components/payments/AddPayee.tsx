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
  type PayeeNameCheck,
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
  const [nameCheck, setNameCheck] = useState<PayeeNameCheck>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<{ message: string; field?: string }>();

  function choose(next: Rail) {
    setRail(next);
    setNameCheck(undefined);
    setError(undefined);
  }

  function change(name: FieldName, value: string) {
    setValues(current => ({ ...current, [name]: value }));
    if (error?.field === name) setError(undefined);
    if (name === 'billerCode') setBiller(undefined);
    setNameCheck(undefined);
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

  /** Null when the name fits or can't be checked, so the payee can be saved straight away. */
  async function mismatch(request: PayeeCreateRequest) {
    if (rail !== 'ACCOUNT') return null;
    try {
      const check = await PayeesAPI.checkName({
        name: request.name ?? '',
        bsb: request.bsb ?? '',
        accountNumber: request.accountNumber ?? '',
      });
      return check.result === 'CLOSE_MATCH' || check.result === 'NO_MATCH'
        ? check
        : null;
    } catch (failure) {
      // A refusal is about the details themselves. A check that got no answer doesn't stop the save.
      if (failure instanceof BankingError && failure.refused) throw failure;
      return null;
    }
  }

  async function save(name?: string, checked = false) {
    setError(undefined);
    setSaving(true);
    try {
      const request: PayeeCreateRequest = { rail };
      for (const field of fields[rail])
        request[field.name] = (values[field.name] ?? '').trim();
      if (name) request.name = name;
      const doubt = checked ? null : await mismatch(request);
      if (doubt) {
        setNameCheck(doubt);
        return;
      }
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
      onSubmit={(event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        void save();
      }}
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
          {rail === 'ACCOUNT'
            ? 'We check the name on accounts at this bank. For other banks we can’t, so confirm'
            : 'We can’t check that the name matches the PayID. Confirm'}{' '}
          the details with the person you&apos;re paying, using contact details
          you already trust.
        </p>
      )}

      {nameCheck && (
        <div
          role='alert'
          className='rounded-2xl border border-amber-300 bg-amber-50 px-4 py-3 text-sm text-amber-950'
        >
          <p className='font-semibold'>
            {nameCheck.accountName
              ? `The name on this account is ${nameCheck.accountName}`
              : 'The name doesn’t match this account'}
          </p>
          <p className='mt-1'>
            {nameCheck.accountName
              ? 'That’s close to what you entered. Check it’s who you mean to pay.'
              : 'Someone may have given you the wrong details, or this could be a scam. Call the person on a number you already have before you pay.'}
          </p>
          <div className='mt-3 flex flex-wrap gap-3'>
            {nameCheck.accountName && (
              <Button
                type='button'
                size='sm'
                disabled={saving}
                onClick={() => save(nameCheck.accountName!, true)}
              >
                Use {nameCheck.accountName}
              </Button>
            )}
            <Button
              type='button'
              size='sm'
              variant='outline'
              disabled={saving}
              onClick={() => save(undefined, true)}
            >
              Save anyway
            </Button>
          </div>
        </div>
      )}

      <div className='flex flex-wrap gap-3'>
        {!nameCheck && (
          <Button type='submit' isLoading={saving}>
            Save and continue
          </Button>
        )}
        {onCancel && (
          <Button type='button' variant='outline' onClick={onCancel}>
            Cancel
          </Button>
        )}
      </div>
    </form>
  );
}
