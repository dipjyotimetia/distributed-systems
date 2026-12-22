import type { PaginatedResponse } from '@/lib/api/client';
import type { Transaction } from '@/lib/api/transactions';
import { formatDayHeading, toDate } from '@/lib/format';

/**
 * transactions-service answers an unfiltered list with an array and a filtered one (for example
 * `?accountId=`) with a page, so every caller reads both shapes the same way.
 */
export function rowsFrom(
  data: PaginatedResponse<Transaction> | Transaction[] | undefined | null,
) {
  if (!data) return { rows: [] as Transaction[], totalPages: 1 };
  if (Array.isArray(data)) return { rows: data, totalPages: 1 };
  return {
    rows: Array.isArray(data.content) ? data.content : [],
    totalPages: Math.max(data.totalPages || 1, 1),
  };
}

export type Direction = 'in' | 'out' | 'between';

/**
 * Which way the money went, from the customer's side. A transfer between two of their accounts
 * is neither in nor out overall, but seen from one of those accounts it is.
 */
export function directionOf(
  transaction: Transaction,
  accountId?: number,
  ownAccountIds?: ReadonlySet<number>,
): Direction {
  if (accountId !== undefined) {
    if (
      transaction.toAccountId === accountId &&
      transaction.fromAccountId !== accountId
    )
      return 'in';
    if (
      transaction.fromAccountId === accountId &&
      transaction.toAccountId !== accountId
    )
      return 'out';
  }
  if (transaction.type === 'DEPOSIT') return 'in';
  if (transaction.type === 'WITHDRAWAL') return 'out';
  if (ownAccountIds && transaction.type === 'TRANSFER') {
    const fromOwn =
      transaction.fromAccountId !== undefined &&
      ownAccountIds.has(transaction.fromAccountId);
    const toOwn =
      transaction.toAccountId !== undefined &&
      ownAccountIds.has(transaction.toAccountId);
    if (fromOwn && !toOwn) return 'out';
    if (toOwn && !fromOwn) return 'in';
  }
  return 'between';
}

const typeLabels: Record<Transaction['type'], string> = {
  DEPOSIT: 'Deposit',
  WITHDRAWAL: 'Withdrawal',
  TRANSFER: 'Transfer',
};

/** The line a customer recognises first: who they paid or who paid them, else the description. */
export function transactionTitle(transaction: Transaction) {
  return (
    transaction.counterpartyName?.trim() ||
    transaction.description?.trim() ||
    typeLabels[transaction.type] ||
    'Transaction'
  );
}

export const categoryLabels: Record<string, string> = {
  INCOME: 'Income',
  TRANSFER: 'Transfer',
  CASH: 'Cash',
  GROCERIES: 'Groceries',
  DINING: 'Eating out',
  TRANSPORT: 'Transport',
  TRAVEL: 'Travel',
  UTILITIES: 'Bills and utilities',
  SHOPPING: 'Shopping',
  HEALTH: 'Health',
  ENTERTAINMENT: 'Entertainment',
  EDUCATION: 'Education',
  INSURANCE: 'Insurance',
  FEES: 'Fees and charges',
  OTHER: 'Other',
};

/** "Groceries" for GROCERIES; falls back to the transaction type when there is no category. */
export function categoryLabel(transaction: Transaction) {
  if (transaction.category && categoryLabels[transaction.category]) {
    return categoryLabels[transaction.category];
  }
  return typeLabels[transaction.type] ?? 'Transaction';
}

/** Transactions that never moved money: they are shown struck through and left out of totals. */
export function didNotSettle(transaction: Transaction) {
  return transaction.status === 'FAILED' || transaction.status === 'CANCELLED';
}

export type DayGroup = { key: string; heading: string; items: Transaction[] };

/** Splits activity (newest first) into days, each with a "Today" / "Yesterday" style heading. */
export function groupByDay(
  transactions: readonly Transaction[],
  now: Date = new Date(),
): DayGroup[] {
  const groups: DayGroup[] = [];
  for (const transaction of transactions) {
    const date = toDate(transaction.createdAt);
    const key = Number.isNaN(date.getTime())
      ? 'unknown'
      : `${date.getFullYear()}-${date.getMonth()}-${date.getDate()}`;
    let group = groups.find(item => item.key === key);
    if (!group) {
      group = {
        key,
        heading: formatDayHeading(transaction.createdAt, now),
        items: [],
      };
      groups.push(group);
    }
    group.items.push(transaction);
  }
  return groups;
}
