'use client';

import React from 'react';
import TransactionRow from './TransactionRow';
import type { Transaction } from '@/lib/api/transactions';
import { groupByDay } from '@/lib/activity';

interface ActivityListProps {
  transactions: readonly Transaction[];
  accountId?: number;
  fallbackCurrency?: string;
  /** The customer's own account ids, so a transfer to or from someone else is signed. */
  ownAccountIds?: ReadonlySet<number>;
  /** Currency for a transaction that carries none, e.g. the currency of its account. */
  currencyFor?: (transaction: Transaction) => string | undefined;
  renderActions?: (transaction: Transaction) => React.ReactNode;
  renderDetails?: (transaction: Transaction) => React.ReactNode;
}

/** Activity grouped under day headings (Today, Yesterday, Wednesday 16 December…). */
const ActivityList: React.FC<ActivityListProps> = ({
  transactions,
  accountId,
  fallbackCurrency,
  currencyFor,
  ownAccountIds,
  renderActions,
  renderDetails,
}) => {
  const groups = groupByDay(transactions);
  return (
    <div>
      {groups.map(group => (
        <div key={group.key} role='group' aria-labelledby={`day-${group.key}`}>
          <h3
            id={`day-${group.key}`}
            className='border-b border-line pb-2 pt-4 text-xs font-semibold uppercase tracking-[0.12em] text-ink/65 first:pt-0'
          >
            {group.heading}
          </h3>
          <ul className='divide-y divide-line/70'>
            {group.items.map(transaction => (
              <li key={transaction.id}>
                <TransactionRow
                  transaction={transaction}
                  accountId={accountId}
                  ownAccountIds={ownAccountIds}
                  fallbackCurrency={
                    currencyFor?.(transaction) ?? fallbackCurrency
                  }
                  actions={renderActions?.(transaction)}
                >
                  {renderDetails?.(transaction)}
                </TransactionRow>
              </li>
            ))}
          </ul>
        </div>
      ))}
    </div>
  );
};

export default ActivityList;
