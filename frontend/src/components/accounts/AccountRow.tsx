import React from 'react';
import Link from 'next/link';
import {
  ChevronRight,
  CreditCard,
  PiggyBank,
  TrendingUp,
  Wallet,
  type LucideIcon,
} from 'lucide-react';
import Money from '@/components/ui/Money';
import StatusPill from '@/components/ui/StatusPill';
import type { Account } from '@/lib/api/accounts';
import {
  accountName,
  availableFunds,
  maskAccount,
  productName,
} from '@/lib/format';

const icons: Record<string, LucideIcon> = {
  CHECKING: Wallet,
  SAVINGS: PiggyBank,
  CREDIT: CreditCard,
  INVESTMENT: TrendingUp,
};

export function AccountIcon({
  accountType,
  className = '',
}: {
  accountType: string;
  className?: string;
}) {
  const Icon = icons[accountType] ?? Wallet;
  return (
    <span
      className={`flex h-10 w-10 shrink-0 items-center justify-center rounded-full bg-[#f1ead9] text-ink ${className}`}
      aria-hidden='true'
    >
      <Icon className='h-[18px] w-[18px]' strokeWidth={1.8} />
    </span>
  );
}

/**
 * One account in a list: name and masked number on the left, balance and available funds on
 * the right. Status shows only when the account is not active, as banking apps do.
 */
const AccountRow: React.FC<{ account: Account }> = ({ account }) => {
  const name = accountName(account);
  const available = availableFunds(account);
  const showAvailable = available !== account.balance;
  return (
    <Link
      href={`/accounts/${account.id}`}
      className='group flex items-center gap-4 rounded-2xl px-3 py-3 transition-colors hover:bg-[#f6f1e6] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
    >
      <AccountIcon accountType={account.accountType} />
      <div className='min-w-0 flex-1'>
        <p className='truncate text-sm font-semibold text-ink'>{name}</p>
        <p className='mt-0.5 text-xs text-ink/65'>
          {name !== productName(account.accountType) &&
            `${productName(account.accountType)} · `}
          <span className='font-mono'>
            {maskAccount(account.accountNumber)}
          </span>
          {account.currency && account.currency !== 'AUD'
            ? ` · ${account.currency}`
            : ''}
        </p>
      </div>
      <div className='text-right'>
        <Money
          amount={account.balance}
          currency={account.currency}
          className='text-base font-semibold'
        />
        {showAvailable && (
          <p className='mt-0.5 text-xs text-ink/65'>
            <Money
              amount={available}
              currency={account.currency}
              className='text-ink/65'
            />{' '}
            available
          </p>
        )}
        {account.status !== 'ACTIVE' && (
          <div className='mt-1'>
            <StatusPill status={account.status} />
          </div>
        )}
      </div>
      <ChevronRight
        className='h-4 w-4 shrink-0 text-ink/30 group-hover:text-ink/60'
        aria-hidden='true'
      />
    </Link>
  );
};

export default AccountRow;
