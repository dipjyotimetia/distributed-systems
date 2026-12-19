import React from 'react';
import { DEFAULT_CURRENCY, formatMoney } from '@/lib/format';

interface MoneyProps {
  amount: number;
  currency?: string | null;
  /** credit shows +$ in green, debit shows −$; leave unset for a plain balance. */
  signed?: 'credit' | 'debit';
  /** For money that never moved (failed or cancelled): struck through and muted. */
  muted?: boolean;
  className?: string;
}

const Money: React.FC<MoneyProps> = ({
  amount,
  currency,
  signed,
  muted = false,
  className = '',
}) => {
  const code = currency || DEFAULT_CURRENCY;
  const prefix = signed === 'credit' ? '+' : signed === 'debit' ? '−' : '';
  const value = signed ? Math.abs(amount) : amount;
  const tone = muted
    ? 'text-ink/65 line-through'
    : signed === 'credit'
      ? 'text-emerald-700'
      : 'text-ink';

  return (
    <span className={`money whitespace-nowrap ${tone} ${className}`}>
      {prefix}
      {formatMoney(value, code)}
    </span>
  );
};

export default Money;
