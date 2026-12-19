'use client';

import React from 'react';
import TransactionRow from './TransactionRow';
import type { Transaction } from '@/lib/api/transactions';
import { groupByDay } from '@/lib/activity';

interface ActivityListProps {
  transactions: readonly Transaction[];
  accountId?: number;
  fallbackCurrency?: string;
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
  renderActions,
  renderDetails,
}) => {
  const groups = groupByDay(transactions);
  return (
    <div>
      {groups.map(group => (
        <section key={group.key} aria-labelledby={`day-${group.key}`}>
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
        </section>
      ))}
    </div>
  );
};

export default ActivityList;
