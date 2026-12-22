import {
  directionOf,
  groupByDay,
  rowsFrom,
  transactionTitle,
} from '@/lib/activity';
import type { Transaction } from '@/lib/api/transactions';
import {
  accountName,
  formatDayHeading,
  formatMoney,
  maskAccount,
  toDate,
  totalsByCurrency,
} from '@/lib/format';

const tx = (overrides: Partial<Transaction>): Transaction => ({
  id: 1,
  userId: 1,
  type: 'TRANSFER',
  amount: 10,
  description: 'Rent share',
  status: 'COMPLETED',
  createdAt: '2026-12-19T00:00:00Z',
  ...overrides,
});

describe('format', () => {
  it('shows AUD as dollars and other currencies by code', () => {
    expect(formatMoney(1234.5)).toBe('$1,234.50');
    expect(formatMoney(1234.5, 'USD')).toMatch(/^USD\s1,234\.50$/);
  });

  it('masks all but the last four digits', () => {
    expect(maskAccount('062-000 1234 5678')).toBe('•••• 5678');
  });

  it('prefers the nickname, then the product name', () => {
    expect(accountName({ accountType: 'CHECKING', nickname: '  ' })).toBe(
      'Everyday account',
    );
    expect(
      accountName({ accountType: 'SAVINGS', nickname: 'House deposit' }),
    ).toBe('House deposit');
  });

  it('lists AUD first when totalling by currency', () => {
    expect(
      totalsByCurrency([
        { balance: 1, currency: 'EUR' },
        { balance: 2, currency: 'AUD' },
        { balance: 3, currency: 'AUD' },
      ]),
    ).toEqual([
      ['AUD', 5],
      ['EUR', 1],
    ]);
  });

  it('names recent days in words', () => {
    const now = new Date(2026, 11, 19, 9, 30);
    expect(formatDayHeading(new Date(2026, 11, 19, 1), now)).toBe('Today');
    expect(formatDayHeading(new Date(2026, 11, 18, 23), now)).toBe('Yesterday');
    expect(formatDayHeading(new Date(2026, 11, 16, 12), now)).toBe(
      'Wednesday 16 December',
    );
    expect(formatDayHeading('not a date', now)).toBe('Date unavailable');
  });
});

describe('activity', () => {
  it('reads a transfer from the side of the account being viewed', () => {
    const transfer = tx({ fromAccountId: 1, toAccountId: 2 });
    expect(directionOf(transfer, 1)).toBe('out');
    expect(directionOf(transfer, 2)).toBe('in');
    expect(directionOf(transfer)).toBe('between');
  });

  it('signs a transfer with only one side among the customer’s accounts', () => {
    const own = new Set([1, 2]);
    expect(
      directionOf(tx({ fromAccountId: 1, toAccountId: 9 }), undefined, own),
    ).toBe('out');
    expect(
      directionOf(tx({ fromAccountId: 9, toAccountId: 2 }), undefined, own),
    ).toBe('in');
    expect(
      directionOf(tx({ fromAccountId: 1, toAccountId: 2 }), undefined, own),
    ).toBe('between');
  });

  it('titles a transaction by who it was with when known', () => {
    expect(transactionTitle(tx({ counterpartyName: 'Origin Energy' }))).toBe(
      'Origin Energy',
    );
    expect(transactionTitle(tx({ description: '' }))).toBe('Transfer');
  });

  it('reads both the array and the page answers', () => {
    expect(rowsFrom([tx({})]).rows).toHaveLength(1);
    expect(
      rowsFrom({ content: [tx({}), tx({ id: 2 })], totalPages: 3 } as never),
    ).toMatchObject({
      totalPages: 3,
    });
    expect(rowsFrom(undefined).rows).toEqual([]);
  });

  it('groups activity under day headings, newest first', () => {
    const now = new Date(2026, 11, 19, 12);
    const groups = groupByDay(
      [
        tx({ id: 3, createdAt: new Date(2026, 11, 19, 9).toISOString() }),
        tx({ id: 2, createdAt: new Date(2026, 11, 19, 8).toISOString() }),
        tx({ id: 1, createdAt: new Date(2026, 11, 18, 8).toISOString() }),
      ],
      now,
    );
    expect(
      groups.map(group => [group.heading, group.items.map(item => item.id)]),
    ).toEqual([
      ['Today', [3, 2]],
      ['Yesterday', [1]],
    ]);
  });
});

it('reads a zone-less service time as UTC, not as the browser zone', () => {
  expect(toDate('2026-12-22T00:49:54.656305').toISOString()).toBe(
    '2026-12-22T00:49:54.656Z',
  );
  expect(toDate('2026-12-22T00:49:54+11:00').toISOString()).toBe(
    '2026-12-21T13:49:54.000Z',
  );
});
