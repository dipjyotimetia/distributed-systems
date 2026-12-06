export function formatMoney(amount: number, currency = 'USD') {
  const safeCurrency = currency || 'USD';

  try {
    return new Intl.NumberFormat('en-US', {
      style: 'currency',
      currency: safeCurrency,
    }).format(amount);
  } catch {
    return new Intl.NumberFormat('en-US', {
      style: 'currency',
      currency: 'USD',
    }).format(amount);
  }
}

export function maskAccount(accountNumber: string) {
  const compact = accountNumber.replace(/\s/g, '');
  return `****${compact.slice(-4)}`;
}

export function formatAccountType(accountType: string) {
  return accountType.charAt(0).toUpperCase() + accountType.slice(1).toLowerCase();
}

/**
 * Sums balances per currency. Amounts in different currencies cannot be added together, so a
 * customer with USD and EUR accounts gets one total for each, sorted by currency code.
 */
export function totalsByCurrency(
  items: ReadonlyArray<{ balance: number; currency?: string | null }>,
): Array<[currency: string, total: number]> {
  const totals = new Map<string, number>();
  for (const item of items) {
    const currency = item.currency || 'USD';
    totals.set(currency, (totals.get(currency) ?? 0) + item.balance);
  }
  return [...totals.entries()].sort(([a], [b]) => a.localeCompare(b));
}
