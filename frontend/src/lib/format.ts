/**
 * Display formatting for the customer UI. The platform is an Australian bank: accounts default
 * to AUD and dates read the Australian way (19 Dec 2026). Amounts in other currencies keep
 * their own code so A$ and US$ are never confused.
 */
export const LOCALE = 'en-AU';
export const DEFAULT_CURRENCY = 'AUD';

type MoneyOptions = {
  signDisplay?: 'auto' | 'always' | 'exceptZero' | 'never';
};

function moneyFormatter(currency: string, options: MoneyOptions = {}) {
  return new Intl.NumberFormat(LOCALE, {
    style: 'currency',
    currency,
    currencyDisplay: currency === DEFAULT_CURRENCY ? 'narrowSymbol' : 'symbol',
    signDisplay: options.signDisplay ?? 'auto',
  });
}

export function formatMoney(
  amount: number,
  currency = DEFAULT_CURRENCY,
  options: MoneyOptions = {},
) {
  const safeCurrency = currency || DEFAULT_CURRENCY;
  try {
    return moneyFormatter(safeCurrency, options).format(amount);
  } catch {
    return moneyFormatter(DEFAULT_CURRENCY, options).format(amount);
  }
}

/** Last four digits only, for lists and pickers: "•••• 5678". */
export function maskAccount(accountNumber: string) {
  const compact = accountNumber.replace(/\s/g, '');
  return `•••• ${compact.slice(-4)}`;
}

/** "999-001" for 999001, the way Australian banks print a BSB. */
export function formatBsb(bsb: string) {
  const digits = bsb.replace(/\D/g, '');
  return digits.length === 6 ? `${digits.slice(0, 3)}-${digits.slice(3)}` : bsb;
}

export function formatAccountType(accountType: string) {
  return (
    accountType.charAt(0).toUpperCase() + accountType.slice(1).toLowerCase()
  );
}

const productNames: Record<string, string> = {
  CHECKING: 'Everyday account',
  SAVINGS: 'Savings account',
  CREDIT: 'Credit account',
  INVESTMENT: 'Investment account',
};

/** The product name a customer recognises, e.g. CHECKING is an "Everyday account". */
export function productName(accountType: string) {
  return (
    productNames[accountType] ?? `${formatAccountType(accountType)} account`
  );
}

/** A credit card borrows up to a limit. Other accounts, prepaid credit accounts included, have none. */
export function isCreditCard(account: { creditLimit?: number | null }) {
  return typeof account.creditLimit === 'number';
}

/** What kind of account this is, e.g. "Everyday account" or "Credit card". */
export function accountKind(account: {
  accountType: string;
  creditLimit?: number | null;
}) {
  return isCreditCard(account)
    ? 'Credit card'
    : productName(account.accountType);
}

/** The account's nickname when the customer gave it one, otherwise its product name. */
export function accountName(account: {
  accountType: string;
  nickname?: string | null;
  creditLimit?: number | null;
}) {
  const nickname = account.nickname?.trim();
  return nickname ? nickname : accountKind(account);
}

/**
 * Sums balances per currency. Amounts in different currencies cannot be added together, so a
 * customer with AUD and USD accounts gets one total for each: AUD first, then by currency code.
 */
export function totalsByCurrency(
  items: ReadonlyArray<{ balance: number; currency?: string | null }>,
): Array<[currency: string, total: number]> {
  const totals = new Map<string, number>();
  for (const item of items) {
    const currency = item.currency || DEFAULT_CURRENCY;
    totals.set(currency, (totals.get(currency) ?? 0) + item.balance);
  }
  return [...totals.entries()].sort(([a], [b]) => {
    if (a === b) return 0;
    if (a === DEFAULT_CURRENCY) return -1;
    if (b === DEFAULT_CURRENCY) return 1;
    return a.localeCompare(b);
  });
}

/** Funds the customer can spend now: the available balance when the API sends one. */
export function availableFunds(account: {
  balance: number;
  availableBalance?: number | null;
}) {
  return typeof account.availableBalance === 'number'
    ? account.availableBalance
    : account.balance;
}

/**
 * Reads a time from the API. transactions-service sends UTC times with no zone ("2026-12-22T00:49:54"),
 * which a browser would otherwise read as local time and show up to 11 hours out in Australia.
 */
export function toDate(value: string | Date) {
  if (value instanceof Date) return value;
  return new Date(
    /^\d{4}-\d{2}-\d{2}T[\d:.]+$/.test(value) ? `${value}Z` : value,
  );
}

function isValid(date: Date) {
  return !Number.isNaN(date.getTime());
}

/** "19 Dec 2026" */
export function formatDate(value: string | Date | undefined | null) {
  if (!value) return '';
  const date = toDate(value);
  if (!isValid(date)) return '';
  return date.toLocaleDateString(LOCALE, {
    day: 'numeric',
    month: 'short',
    year: 'numeric',
  });
}

/** "19 Dec 2026" for a calendar date like "2026-12-19", which has no time or zone. */
export function formatCalendarDate(value: string) {
  const [year, month, day] = value.split('-').map(Number);
  return formatDate(new Date(year, month - 1, day));
}

/** Today in Sydney as "2026-12-19", the bank's day for payments and limits. */
export function bankToday(now: Date = new Date()) {
  return new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Australia/Sydney',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).format(now);
}

/** The moment a calendar date like "2026-12-01" begins in Sydney, which can be 10 or 11 hours ahead of UTC. */
export function bankMidnight(date: string) {
  const midnight = Date.parse(`${date}T00:00:00Z`);
  for (const offset of [11, 10]) {
    const start = new Date(midnight - offset * 3_600_000);
    if (bankToday(start) === date) return start;
  }
  throw new RangeError(`Not a calendar date: ${date}`);
}

/** "19 Dec 2026, 9:30 am" */
export function formatDateTime(value: string | Date | undefined | null) {
  if (!value) return '';
  const date = toDate(value);
  if (!isValid(date)) return '';
  return date.toLocaleString(LOCALE, {
    day: 'numeric',
    month: 'short',
    year: 'numeric',
    hour: 'numeric',
    minute: '2-digit',
  });
}

/** "9:30 am" */
export function formatTime(value: string | Date | undefined | null) {
  if (!value) return '';
  const date = toDate(value);
  if (!isValid(date)) return '';
  return date.toLocaleTimeString(LOCALE, {
    hour: 'numeric',
    minute: '2-digit',
  });
}

function startOfDay(date: Date) {
  return new Date(date.getFullYear(), date.getMonth(), date.getDate());
}

/** Heading for a day of activity: "Today", "Yesterday", "Wednesday 16 December" (year if not this year). */
export function formatDayHeading(
  value: string | Date | undefined | null,
  now: Date = new Date(),
) {
  const date = value ? toDate(value) : new Date(Number.NaN);
  if (!isValid(date)) return 'Date unavailable';
  const days = Math.round(
    (startOfDay(now).getTime() - startOfDay(date).getTime()) / 86_400_000,
  );
  if (days === 0) return 'Today';
  if (days === 1) return 'Yesterday';
  return date.toLocaleDateString(LOCALE, {
    weekday: 'long',
    day: 'numeric',
    month: 'long',
    ...(date.getFullYear() === now.getFullYear() ? {} : { year: 'numeric' }),
  });
}

/** "Good morning" / "Good afternoon" / "Good evening" for the hour of `now`. */
export function greeting(now: Date = new Date()) {
  const hour = now.getHours();
  if (hour < 12) return 'Good morning';
  if (hour < 18) return 'Good afternoon';
  return 'Good evening';
}
