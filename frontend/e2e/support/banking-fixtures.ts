import type { Page, Route } from '@playwright/test';

/**
 * Sample customer data for the mocked banking UI tests. The CI e2e job serves the built app
 * with every backend unreachable, so these tests answer the browser's `/api/v1/*` calls with
 * `page.route` instead. Dates are relative to NOW so "Today" and "Yesterday" stay stable.
 */
export const NOW = new Date('2026-12-19T09:30:00+11:00');

// Built in Sydney time (UTC+11 in December) whatever the runner's timezone is, so a row
// stamped "today at 8:12" stays under the "Today" heading in the browser's Sydney clock.
const daysAgo = (days: number, hour = 10, minute = 0) =>
  new Date(Date.UTC(2026, 11, 19 - days, hour - 11, minute)).toISOString();

export const user = {
  id: 7,
  username: 'alex.chen',
  email: 'alex.chen@example.com',
  roles: ['USER'],
  createdAt: '2025-03-02T09:00:00Z',
  updatedAt: '2026-12-01T09:00:00Z',
};

export const accounts = [
  {
    id: 101,
    userId: 7,
    accountNumber: '062-000 1234 5678',
    accountType: 'CHECKING',
    balance: 4821.37,
    heldAmount: 120,
    availableBalance: 4701.37,
    currency: 'AUD',
    status: 'ACTIVE',
    nickname: null,
    createdAt: '2025-03-02T09:00:00Z',
    updatedAt: daysAgo(0, 8),
  },
  {
    id: 102,
    userId: 7,
    accountNumber: '062-000 8765 4321',
    accountType: 'SAVINGS',
    balance: 18250,
    heldAmount: 0,
    availableBalance: 18250,
    currency: 'AUD',
    status: 'ACTIVE',
    nickname: 'House deposit',
    createdAt: '2025-03-02T09:05:00Z',
    updatedAt: daysAgo(2),
  },
  {
    id: 103,
    userId: 7,
    accountNumber: '062-000 5550 1199',
    accountType: 'CHECKING',
    balance: 640.12,
    heldAmount: 0,
    availableBalance: 640.12,
    currency: 'USD',
    status: 'ACTIVE',
    nickname: 'Travel USD',
    createdAt: '2026-06-11T09:05:00Z',
    updatedAt: daysAgo(6),
  },
];

type MockTransaction = {
  id: number;
  userId: number;
  type: 'DEPOSIT' | 'WITHDRAWAL' | 'TRANSFER';
  amount: number;
  currency: string;
  description: string;
  status: string;
  createdAt: string;
  processedAt: string;
  fromAccountId?: number;
  toAccountId?: number;
  category?: string;
  counterpartyName?: string;
};

const tx = (
  id: number,
  type: MockTransaction['type'],
  amount: number,
  description: string,
  createdAt: string,
  extra: Partial<MockTransaction> = {},
): MockTransaction => ({
  id,
  userId: 7,
  type,
  amount,
  currency: 'AUD',
  description,
  status: 'COMPLETED',
  createdAt,
  processedAt: createdAt,
  ...extra,
});

export const transactions = [
  tx(9012, 'WITHDRAWAL', 86.4, 'Card purchase', daysAgo(0, 8, 12), {
    fromAccountId: 101,
    status: 'PENDING',
    category: 'GROCERIES',
    counterpartyName: 'Harris Farm Markets',
  }),
  tx(9011, 'TRANSFER', 500, 'Weekly savings', daysAgo(0, 7, 0), {
    fromAccountId: 101,
    toAccountId: 102,
    category: 'TRANSFER',
  }),
  tx(9010, 'WITHDRAWAL', 4.8, 'Coffee', daysAgo(1, 8, 40), {
    fromAccountId: 101,
    category: 'DINING',
    counterpartyName: 'Single O Surry Hills',
  }),
  tx(9009, 'DEPOSIT', 3920.55, 'Salary', daysAgo(1, 6, 2), {
    toAccountId: 101,
    category: 'INCOME',
    counterpartyName: 'Northwind Pty Ltd',
  }),
  tx(9008, 'WITHDRAWAL', 64.99, 'Electricity bill', daysAgo(3, 12, 30), {
    fromAccountId: 101,
    category: 'UTILITIES',
    counterpartyName: 'Origin Energy',
  }),
  tx(9007, 'WITHDRAWAL', 38.2, 'Opal top up', daysAgo(4, 17, 5), {
    fromAccountId: 101,
    category: 'TRANSPORT',
    counterpartyName: 'Transport for NSW',
  }),
  tx(9006, 'WITHDRAWAL', 129, 'Online order', daysAgo(5, 20, 45), {
    fromAccountId: 101,
    status: 'HELD',
    category: 'SHOPPING',
    counterpartyName: 'JB Hi-Fi',
  }),
  tx(9005, 'WITHDRAWAL', 250, 'Rent share', daysAgo(6, 9), {
    fromAccountId: 101,
    status: 'FAILED',
    category: 'OTHER',
  }),
];

const page = <T>(content: T[]) => ({
  content,
  totalPages: 1,
  totalElements: content.length,
  size: 20,
  number: 0,
  first: true,
  last: true,
  numberOfElements: content.length,
  empty: content.length === 0,
});

const summary = {
  totalTransactions: transactions.length,
  totalDeposits: 1,
  totalWithdrawals: 6,
  totalTransfers: 1,
  pendingTransactions: 1,
  completedTransactions: 5,
  failedTransactions: 1,
};

function json(route: Route, body: unknown, status = 200) {
  return route.fulfill({
    status,
    contentType: 'application/json',
    body: JSON.stringify(body),
  });
}

/** Signs the browser in as `user` and answers every banking call with the sample data. */
export async function mockBankingApi(
  page_: Page,
  options: { signedIn?: boolean } = {},
) {
  const signedIn = options.signedIn ?? true;
  await page_.clock.setFixedTime(NOW);
  await page_.route('**/api/**', async route => {
    const url = new URL(route.request().url());
    const path = url.pathname;
    const method = route.request().method();

    if (path === '/api/otel' || path.startsWith('/api/otel/'))
      return route.fulfill({ status: 204 });
    if (path === '/api/v1/users/profile') {
      return signedIn
        ? json(route, { success: true, data: user })
        : json(route, { success: false, message: 'Unauthorized' }, 401);
    }
    if (path === '/api/v1/users/refresh')
      return json(route, { message: 'Unauthorized' }, 401);
    if (path === '/api/v1/accounts' && method === 'GET')
      return json(route, accounts);
    const accountMatch = path.match(/^\/api\/v1\/accounts\/(\d+)$/);
    if (accountMatch && method === 'GET') {
      const account = accounts.find(
        item => item.id === Number(accountMatch[1]),
      );
      return account
        ? json(route, account)
        : json(route, { message: 'Not found' }, 404);
    }
    if (/^\/api\/v1\/accounts\/\d+\/transactions\/summary$/.test(path))
      return json(route, summary);
    if (/^\/api\/v1\/accounts\/\d+\/statement-jobs$/.test(path)) {
      return json(route, { items: [], hasMore: false });
    }
    const balancesMatch = path.match(/^\/api\/v2\/accounts\/(\d+)\/balances$/);
    if (balancesMatch) {
      const account = accounts.find(
        item => item.id === Number(balancesMatch[1]),
      );
      if (!account) return json(route, { message: 'Not found' }, 404);
      return json(route, {
        currency: account.currency,
        postedBalance: account.balance.toFixed(2),
        heldAmount: account.heldAmount.toFixed(2),
        availableBalance: account.availableBalance.toFixed(2),
        asOf: NOW.toISOString(),
      });
    }
    if (path === '/api/v1/transactions/recent') {
      const limit = Number(url.searchParams.get('limit') ?? 10);
      return json(route, transactions.slice(0, limit));
    }
    if (path === '/api/v1/transactions/summary') return json(route, summary);
    if (path === '/api/v1/transactions' && method === 'GET') {
      const accountId = url.searchParams.get('accountId');
      const rows = accountId
        ? transactions.filter(
            item =>
              String(item.fromAccountId ?? '') === accountId ||
              String(item.toAccountId ?? '') === accountId,
          )
        : transactions;
      return json(route, url.searchParams.size > 0 ? page(rows) : rows);
    }
    if (path === '/api/v1/cards' && method === 'GET') {
      return json(route, {
        cards: [{ token: 'tok_4821', accountId: 101, lastFour: '4821' }],
      });
    }
    if (path === '/api/v1/notifications') return json(route, []);
    if (path === '/api/v1/payments' && method === 'GET') return json(route, []);
    if (path === '/api/v1/kyc') return json(route, { status: 'APPROVED' });
    return json(route, { message: 'Not mocked in this test' }, 404);
  });
}
