'use client';

import { FormEvent, useEffect, useRef, useState } from 'react';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import Button from '@/components/ui/Button';
import PageHeader from '@/components/ui/PageHeader';
import StatusPill from '@/components/ui/StatusPill';
import { AccountsAPI, Account } from '@/lib/api/accounts';
import { accountName, isCreditCard, maskAccount } from '@/lib/format';
import { apiFetch } from '@/lib/api/fetch';

type IssuedCard = {
  token: string;
  accountId: string | number;
  lastFour: string;
  /** Lifecycle status from cards-service; missing means active. */
  status?: string;
};

const FROZEN = 'CARD_STATUS_FROZEN';
const ACTIVE = 'CARD_STATUS_ACTIVE';

/** One authorization attempt: the request it sends and the idempotency key minted for it. */
type AuthorizeAttempt = { request: string; key: string };
const attemptStorageKey = (token: string) => `banking.card-authorize.${token}`;

/**
 * Returns the idempotency key for this authorization request. A retry of the same request
 * (same card, amount and merchant) after a failure that gave no answer reuses the saved key,
 * so the card is not charged twice; any other request is a new attempt with a fresh key.
 */
function attemptFor(
  token: string,
  request: string,
  current: AuthorizeAttempt | null,
): AuthorizeAttempt {
  if (current?.request === request) return current;
  let saved: AuthorizeAttempt | null = null;
  try {
    saved = JSON.parse(
      sessionStorage.getItem(attemptStorageKey(token)) ?? 'null',
    );
  } catch {
    saved = null;
  }
  if (saved?.request === request && typeof saved.key === 'string') return saved;
  const next = { request, key: crypto.randomUUID() };
  try {
    sessionStorage.setItem(attemptStorageKey(token), JSON.stringify(next));
  } catch {
    // The key still protects retries made from this page.
  }
  return next;
}

export default function CardsPage() {
  return (
    <ProtectedRoute>
      <AuthenticatedLayout>
        <Form />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}

function Form() {
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [accountsError, setAccountsError] = useState('');
  const [accountsLoading, setAccountsLoading] = useState(true);
  const [cards, setCards] = useState<IssuedCard[]>([]);
  const [listState, setListState] = useState<'loading' | 'ready' | 'error'>(
    'loading',
  );
  const [token, setToken] = useState('');
  const [changingStatus, setChangingStatus] = useState(false);
  const [result, setResult] = useState('');
  const [error, setError] = useState('');
  const [issuing, setIssuing] = useState(false);
  const [authorizing, setAuthorizing] = useState(false);
  const attempt = useRef<AuthorizeAttempt | null>(null);
  const selected = cards.find(card => card.token === token);
  const lastFour = selected?.lastFour;
  const frozen = selected?.status === FROZEN;

  useEffect(() => {
    let active = true;
    AccountsAPI.getAccounts()
      .then(response => {
        if (!active) return;
        if (response.success && Array.isArray(response.data))
          setAccounts(response.data);
        else
          setAccountsError(response.message || 'Accounts could not be loaded');
      })
      .catch(() => {
        if (active) setAccountsError('Accounts could not be loaded');
      })
      .finally(() => {
        if (active) setAccountsLoading(false);
      });
    return () => {
      active = false;
    };
  }, []);

  useEffect(() => {
    let active = true;
    async function load() {
      try {
        const response = await apiFetch('/api/v1/cards');
        const body = await response.json();
        if (!active) return;
        if (!response.ok) {
          setListState('error');
          setError(body.message || 'Cards could not be loaded');
          return;
        }
        setCards(Array.isArray(body.cards) ? body.cards : []);
        setListState('ready');
      } catch {
        if (active) {
          setListState('error');
          setError('Cards could not be loaded');
        }
      }
    }
    void load();
    return () => {
      active = false;
    };
  }, []);

  function selectCard(card: IssuedCard) {
    setToken(card.token);
    setResult('');
  }

  async function toggleFreeze() {
    if (!selected || changingStatus) return;
    const status = frozen ? ACTIVE : FROZEN;
    const problem = frozen
      ? 'The card could not be unfrozen'
      : 'The card could not be frozen';
    setError('');
    setResult('');
    setChangingStatus(true);
    try {
      const response = await apiFetch('/api/v1/cards', {
        method: 'PATCH',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ cardToken: selected.token, status }),
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok) setError(body.message || problem);
      else
        setCards(current =>
          current.map(card =>
            card.token === selected.token ? { ...card, status } : card,
          ),
        );
    } catch {
      setError(problem);
    } finally {
      setChangingStatus(false);
    }
  }

  async function issue(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const accountId = Number(
      new FormData(event.currentTarget).get('accountId'),
    );
    setError('');
    setResult('');
    setIssuing(true);
    try {
      const response = await apiFetch('/api/v1/cards', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ accountId }),
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok) setError(body.message || 'Card was not issued');
      else {
        const card: IssuedCard = {
          token: body.token,
          accountId,
          lastFour: body.lastFour,
          status: body.status,
        };
        setCards(current => [
          card,
          ...current.filter(item => item.token !== card.token),
        ]);
        setListState('ready');
        selectCard(card);
      }
    } catch {
      setError('Card was not issued');
    } finally {
      setIssuing(false);
    }
  }

  async function authorize(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!token || authorizing) return;
    const data = new FormData(event.currentTarget);
    const request = JSON.stringify({
      cardToken: token,
      amount: String(data.get('amount') ?? ''),
      merchant: String(data.get('merchant') ?? ''),
    });
    const current = attemptFor(token, request, attempt.current);
    attempt.current = current;
    const settle = () => {
      // The server gave a definite answer, so the next authorization is a new attempt.
      attempt.current = null;
      try {
        sessionStorage.removeItem(attemptStorageKey(token));
      } catch {
        // Nothing saved.
      }
    };
    setError('');
    setResult('');
    setAuthorizing(true);
    try {
      const response = await apiFetch('/api/v1/cards/authorize', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({
          ...JSON.parse(request),
          idempotencyKey: current.key,
        }),
      });
      const body = await response.json().catch(() => ({}));
      if (
        response.ok ||
        (response.status >= 400 &&
          response.status < 500 &&
          response.status !== 408 &&
          response.status !== 429)
      ) {
        settle();
      }
      if (!response.ok)
        setError(
          body.message === 'card is frozen'
            ? 'This purchase was declined because the card is frozen.'
            : body.message || 'Authorization failed',
        );
      else
        setResult(`${body.approved ? 'Approved' : 'Declined'}: ${body.reason}`);
    } catch {
      setError(
        'Authorization failed. Authorising again retries the same request safely.',
      );
    } finally {
      setAuthorizing(false);
    }
  }

  // Name the linked account when it is one of the customer's, else fall back to its number.
  function cardAccountLabel(card: IssuedCard) {
    const account = accounts.find(
      item => String(item.id) === String(card.accountId),
    );
    return account
      ? `Linked to ${accountName(account)} ${maskAccount(account.accountNumber)}`
      : `Account ${String(card.accountId)}`;
  }

  const fieldClass =
    'mt-1 w-full rounded-xl border border-line bg-surface p-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass';

  const selectedAccount = accounts.find(
    account => String(account.id) === String(selected?.accountId),
  );
  const onCredit = !!selectedAccount && isCreditCard(selectedAccount);

  return (
    <div className='mx-auto grid max-w-5xl gap-8 lg:grid-cols-[0.9fr_1.1fr]'>
      <div>
        <PageHeader
          eyebrow='Cards'
          title='Cards'
          description='Get a virtual card for any account and use it straight away for online purchases.'
        />
        <div className='relative overflow-hidden rounded-3xl bg-ink p-6 text-canvas shadow-sm sm:p-8'>
          <div className='absolute -right-8 -top-10 h-32 w-32 rounded-full bg-brass/30' />
          <p className='text-xs font-medium uppercase tracking-[0.2em] text-[#d7b56a]'>
            Apex
          </p>
          <p className='mt-10 font-mono text-2xl tracking-[0.18em]'>
            {lastFour ? `•••• •••• •••• ${lastFour}` : '•••• •••• •••• ••••'}
          </p>
          <div className='mt-8 flex items-end justify-between text-sm'>
            <div>
              <p className='text-canvas/65'>Card type</p>
              <p className='mt-1'>
                {onCredit ? 'Virtual credit' : 'Virtual debit'}
              </p>
            </div>
            <p className='text-canvas/70'>
              {!selected ? 'No card selected' : frozen ? 'Frozen' : 'Active'}
            </p>
          </div>
        </div>
        {selected && (
          <div className='mt-4 flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-line bg-surface p-4 text-sm'>
            <p className='flex-1 text-ink/80'>
              {frozen
                ? 'This card is frozen. New purchases are declined until you unfreeze it.'
                : 'Misplaced your card? Freeze it now and unfreeze it any time.'}
            </p>
            <Button
              size='sm'
              variant={frozen ? 'primary' : 'outline'}
              isLoading={changingStatus}
              onClick={toggleFreeze}
            >
              {frozen ? 'Unfreeze card' : 'Freeze card'}
            </Button>
          </div>
        )}
        <section
          className='mt-6 rounded-3xl border border-line bg-surface p-5'
          aria-labelledby='issued-cards'
        >
          <h2 id='issued-cards' className='text-lg font-semibold text-ink'>
            Issued cards
          </h2>
          {listState === 'loading' && (
            <p role='status' className='mt-3 text-sm text-ink/70'>
              Loading cards…
            </p>
          )}
          {listState === 'ready' && cards.length === 0 && (
            <p className='mt-3 text-sm text-ink/70'>No virtual cards yet.</p>
          )}
          {listState === 'ready' && cards.length > 0 && (
            <ul className='mt-3 space-y-2'>
              {cards.map(card => (
                <li key={card.token}>
                  <button
                    type='button'
                    className='w-full rounded-2xl border border-line px-4 py-3 text-left text-sm hover:border-brass focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
                    aria-pressed={token === card.token}
                    onClick={() => selectCard(card)}
                  >
                    <span className='flex items-center justify-between gap-2'>
                      Card ending {card.lastFour}
                      {card.status === FROZEN && <StatusPill status='FROZEN' />}
                    </span>
                    <span className='mt-1 block text-ink/65'>
                      {cardAccountLabel(card)}
                    </span>
                  </button>
                </li>
              ))}
            </ul>
          )}
        </section>
      </div>

      <div className='space-y-6'>
        {error && (
          <p
            role='alert'
            className='rounded-2xl border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800'
          >
            {error}
          </p>
        )}
        <form
          onSubmit={issue}
          className='space-y-3 rounded-3xl border border-line bg-surface p-5'
        >
          <h2 className='text-lg font-semibold text-ink'>Get a virtual card</h2>
          <p className='text-sm text-ink/70'>
            Your virtual card draws from the account you choose. You can use it
            as soon as it&apos;s issued.
          </p>
          {accountsLoading && (
            <p role='status' className='text-sm text-ink/70'>
              Loading accounts...
            </p>
          )}
          {accountsError && (
            <p role='alert' className='text-sm text-red-700'>
              {accountsError}
            </p>
          )}
          {!accountsLoading && !accountsError && accounts.length === 0 && (
            <p className='text-sm text-ink/70'>
              Open an account before issuing a card.
            </p>
          )}
          <label
            className='block text-sm font-medium text-ink'
            htmlFor='card-account'
          >
            Account
            <select
              id='card-account'
              name='accountId'
              className={fieldClass}
              required
              disabled={accounts.length === 0}
            >
              {accounts.map(account => (
                <option key={account.id} value={account.id}>
                  {accountName(account)} ·{' '}
                  {maskAccount(account.accountNumber || String(account.id))}
                </option>
              ))}
            </select>
          </label>
          <Button
            type='submit'
            isLoading={issuing}
            disabled={accounts.length === 0 || accountsLoading || issuing}
          >
            Issue card
          </Button>
        </form>
        <form
          onSubmit={authorize}
          className='space-y-3 rounded-3xl border border-line bg-surface p-5'
        >
          <h2 className='text-lg font-semibold text-ink'>Test a purchase</h2>
          <p className='text-sm text-ink/70'>
            Send a purchase on the selected card, as a shop would at checkout.
          </p>
          <label
            className='block text-sm font-medium text-ink'
            htmlFor='card-amount'
          >
            Amount
            <input
              id='card-amount'
              name='amount'
              defaultValue='10.00'
              className={fieldClass}
              required
            />
          </label>
          <label
            className='block text-sm font-medium text-ink'
            htmlFor='card-merchant'
          >
            Merchant
            <input
              id='card-merchant'
              name='merchant'
              defaultValue='Cafe'
              className={fieldClass}
              required
            />
          </label>
          <Button
            type='submit'
            isLoading={authorizing}
            disabled={!token || authorizing}
          >
            Authorise
          </Button>
          {result && <p className='text-sm text-ink'>{result}</p>}
        </form>
      </div>
    </div>
  );
}
