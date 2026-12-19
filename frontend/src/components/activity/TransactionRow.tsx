import React from 'react';
import {
  ArrowDownLeft,
  ArrowLeftRight,
  ArrowUpRight,
  Banknote,
  Bus,
  Clapperboard,
  GraduationCap,
  HeartPulse,
  Plane,
  Receipt,
  Shield,
  ShoppingBag,
  ShoppingCart,
  Utensils,
  Wallet,
  Zap,
  type LucideIcon,
} from 'lucide-react';
import Money from '@/components/ui/Money';
import StatusPill from '@/components/ui/StatusPill';
import type { Transaction } from '@/lib/api/transactions';
import {
  categoryLabel,
  didNotSettle,
  directionOf,
  transactionTitle,
} from '@/lib/activity';
import { formatTime } from '@/lib/format';

const categoryIcons: Record<string, LucideIcon> = {
  INCOME: Wallet,
  TRANSFER: ArrowLeftRight,
  CASH: Banknote,
  GROCERIES: ShoppingCart,
  DINING: Utensils,
  TRANSPORT: Bus,
  TRAVEL: Plane,
  UTILITIES: Zap,
  SHOPPING: ShoppingBag,
  HEALTH: HeartPulse,
  ENTERTAINMENT: Clapperboard,
  EDUCATION: GraduationCap,
  INSURANCE: Shield,
  FEES: Receipt,
};

const directionIcons: Record<ReturnType<typeof directionOf>, LucideIcon> = {
  in: ArrowDownLeft,
  out: ArrowUpRight,
  between: ArrowLeftRight,
};

interface TransactionRowProps {
  transaction: Transaction;
  /** Read the direction from this account's side (account detail pages). */
  accountId?: number;
  ownAccountIds?: ReadonlySet<number>;
  /** Currency to show when the transaction itself carries none. */
  fallbackCurrency?: string;
  /** Extra controls under the amount, such as Cancel or Dispute. */
  actions?: React.ReactNode;
  /** Extra lines under the title, such as an error for this row. */
  children?: React.ReactNode;
}

/**
 * One line of activity the way banking apps show it: who, what kind and when on the left, the
 * signed amount on the right, and a status only when the money has not simply gone through.
 */
const TransactionRow: React.FC<TransactionRowProps> = ({
  transaction,
  accountId,
  ownAccountIds,
  fallbackCurrency,
  actions,
  children,
}) => {
  const direction = directionOf(transaction, accountId, ownAccountIds);
  const Icon =
    (transaction.category && categoryIcons[transaction.category]) ||
    directionIcons[direction];
  const title = transactionTitle(transaction);
  const showDescription =
    Boolean(transaction.counterpartyName) &&
    Boolean(transaction.description) &&
    transaction.description !== title;
  const time = formatTime(transaction.createdAt);
  const settledNormally = transaction.status === 'COMPLETED';

  return (
    <div className='flex items-start gap-3 py-3'>
      <span
        className={`mt-0.5 flex h-10 w-10 shrink-0 items-center justify-center rounded-full ${
          direction === 'in'
            ? 'bg-emerald-50 text-emerald-700'
            : 'bg-[#f1ead9] text-ink/80'
        }`}
        aria-hidden='true'
      >
        <Icon className='h-[18px] w-[18px]' strokeWidth={1.8} />
      </span>
      <div className='min-w-0 flex-1'>
        <div className='flex items-start justify-between gap-3'>
          <div className='min-w-0'>
            <p className='truncate text-sm font-medium text-ink'>{title}</p>
            <p className='mt-0.5 text-xs text-ink/65'>
              {categoryLabel(transaction)}
              {showDescription ? ` · ${transaction.description}` : ''}
              {time ? ` · ${time}` : ''}
            </p>
          </div>
          <div className='shrink-0 text-right'>
            <Money
              amount={transaction.amount}
              currency={transaction.currency || fallbackCurrency}
              signed={
                direction === 'in'
                  ? 'credit'
                  : direction === 'out'
                    ? 'debit'
                    : undefined
              }
              muted={didNotSettle(transaction)}
              className='text-sm font-semibold'
            />
            {!settledNormally && (
              <div className='mt-1'>
                <StatusPill status={transaction.status} />
              </div>
            )}
          </div>
        </div>
        {children}
        {actions && (
          <div className='mt-2 flex flex-wrap justify-end gap-3'>{actions}</div>
        )}
      </div>
    </div>
  );
};

export default TransactionRow;
