'use client';

import React, { forwardRef, useId } from 'react';
import { Check, LockKeyhole } from 'lucide-react';

export type MovementStep = 'details' | 'review' | 'done';

const steps: Array<{ key: MovementStep; label: string }> = [
  { key: 'details', label: 'Details' },
  { key: 'review', label: 'Review' },
  { key: 'done', label: 'Done' },
];

/** Details → Review → Done, so nothing moves until the customer has seen exactly what will. */
export function MovementSteps({ current }: { current: MovementStep }) {
  const index = steps.findIndex(step => step.key === current);
  return (
    <ol aria-label='Progress' className='mb-6 flex items-center gap-2 text-sm'>
      {steps.map((step, position) => {
        const done = position < index;
        const active = position === index;
        return (
          <li
            key={step.key}
            className='flex flex-1 items-center gap-2'
            aria-current={active ? 'step' : undefined}
          >
            <span
              className={`flex h-7 w-7 shrink-0 items-center justify-center rounded-full text-xs font-semibold ${
                done
                  ? 'bg-emerald-700 text-white'
                  : active
                    ? 'bg-ink text-canvas'
                    : 'bg-[#ebe3d2] text-ink/65'
              }`}
              aria-hidden='true'
            >
              {done ? <Check className='h-3.5 w-3.5' /> : position + 1}
            </span>
            <span className={active ? 'font-medium text-ink' : 'text-ink/65'}>
              {step.label}
              {done && <span className='sr-only'> (completed)</span>}
            </span>
            {position < steps.length - 1 && (
              <span className='h-px flex-1 bg-line' aria-hidden='true' />
            )}
          </li>
        );
      })}
    </ol>
  );
}

/** The summary a customer checks before confirming: label on the left, value on the right. */
export function ReviewDetails({
  rows,
}: {
  rows: Array<[label: string, value: React.ReactNode]>;
}) {
  return (
    <dl className='divide-y divide-line rounded-2xl border border-line'>
      {rows.map(([label, value]) => (
        <div
          key={label}
          className='flex items-start justify-between gap-6 px-4 py-3 text-sm'
        >
          <dt className='text-ink/65'>{label}</dt>
          <dd className='text-right font-medium text-ink'>{value}</dd>
        </div>
      ))}
    </dl>
  );
}

export function SecurityNote({ children }: { children: React.ReactNode }) {
  return (
    <p className='flex items-start gap-2 text-xs text-ink/65'>
      <LockKeyhole className='mt-px h-3.5 w-3.5 shrink-0' aria-hidden='true' />
      <span>{children}</span>
    </p>
  );
}

interface AmountInputProps extends Omit<
  React.InputHTMLAttributes<HTMLInputElement>,
  'type'
> {
  currency: string;
  label?: string;
  helperText?: React.ReactNode;
  error?: string | null;
}

/** A money field with the currency beside the number, sized for the most important input. */
export const AmountInput = forwardRef<HTMLInputElement, AmountInputProps>(
  (
    {
      currency,
      label = 'Amount',
      helperText,
      error,
      id,
      className = '',
      ...props
    },
    ref,
  ) => {
    const generated = useId();
    const inputId = id ?? generated;
    const hintId = `${inputId}-hint`;
    return (
      <div>
        <label
          htmlFor={inputId}
          className='mb-1.5 block text-sm font-medium text-ink'
        >
          {label} ({currency})
        </label>
        <div
          className={`flex items-center rounded-2xl border bg-surface px-4 focus-within:border-brass focus-within:ring-2 focus-within:ring-brass ${
            error ? 'border-red-400' : 'border-line'
          }`}
        >
          <span className='text-lg font-medium text-ink/65' aria-hidden='true'>
            {currency === 'AUD' ? '$' : currency}
          </span>
          <input
            ref={ref}
            id={inputId}
            type='number'
            inputMode='decimal'
            step='0.01'
            aria-describedby={helperText ? hintId : undefined}
            aria-invalid={error ? true : undefined}
            className={`money w-full bg-transparent px-2 py-3 text-2xl font-semibold text-ink placeholder:text-ink/30 focus:outline-none disabled:opacity-60 ${className}`}
            {...props}
          />
        </div>
        {helperText && (
          <p id={hintId} className='mt-1.5 text-sm text-ink/65'>
            {helperText}
          </p>
        )}
      </div>
    );
  },
);
AmountInput.displayName = 'AmountInput';

export const fieldClass =
  'block w-full rounded-xl border border-line bg-surface px-3 py-2.5 text-ink shadow-sm placeholder:text-ink/40 focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass disabled:opacity-60';
