'use client';

import { FormEvent, useState } from 'react';
import Button from '@/components/ui/Button';
import { Alert } from '@/components/ui/Feedback';
import type { Account } from '@/lib/api/accounts';
import {
  DataSharingAPI,
  scopeLabels,
  type Consent,
  type Recipient,
  type Scope,
} from '@/lib/api/data-sharing';
import { accountName, maskAccount } from '@/lib/format';

const BASIC: Scope = 'bank:accounts.basic:read';
const DAY = 86_400;
const periods = [
  { days: 1, label: 'Once (24 hours)' },
  { days: 90, label: '3 months' },
  { days: 180, label: '6 months' },
  { days: 365, label: '12 months' },
];

function toggle<T>(list: T[], item: T) {
  return list.includes(item)
    ? list.filter(other => other !== item)
    : [...list, item];
}

/** Agreeing to share: who with, which data, which accounts and for how long. Nothing is chosen in advance. */
export default function ShareForm({
  recipients,
  accounts,
  onShared,
  onCancel,
}: {
  recipients: Recipient[];
  accounts: Account[];
  onShared: (consent: Consent) => void;
  onCancel: () => void;
}) {
  const [clientId, setClientId] = useState('');
  const [scopes, setScopes] = useState<Scope[]>([]);
  const [accountIds, setAccountIds] = useState<number[]>([]);
  const [days, setDays] = useState(90);
  const [error, setError] = useState('');
  const [sending, setSending] = useState(false);
  const recipient = recipients.find(item => item.clientId === clientId);

  async function share(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!recipient || !scopes.length || !accountIds.length) {
      setError(
        !recipient
          ? 'Choose who to share with.'
          : !scopes.length
            ? 'Choose at least one kind of data.'
            : 'Choose at least one account.',
      );
      return;
    }
    setError('');
    setSending(true);
    try {
      onShared(
        await DataSharingAPI.share({
          recipientClientId: clientId,
          // Balances and transactions can only be shared with the account they belong to.
          scopes: [...new Set([BASIC, ...scopes])],
          accountIds,
          sharingDuration: days * DAY,
        }),
      );
    } catch (failure) {
      setError((failure as Error).message);
      setSending(false);
    }
  }

  const check = 'mt-0.5 h-4 w-4 shrink-0 accent-[#8a6a2f]';

  return (
    <form
      onSubmit={share}
      aria-labelledby='share-heading'
      className='space-y-6 rounded-3xl border border-line bg-surface p-5 sm:p-6'
    >
      <h2 id='share-heading' className='text-lg font-semibold text-ink'>
        Share your data
      </h2>
      <div className='space-y-1'>
        <label
          htmlFor='share-with'
          className='block text-sm font-medium text-ink'
        >
          Share with
        </label>
        <select
          id='share-with'
          value={clientId}
          onChange={event => setClientId(event.target.value)}
          className='block w-full rounded-xl border border-line bg-surface px-3 py-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
        >
          <option value=''>Choose an app or business</option>
          {recipients.map(item => (
            <option key={item.clientId} value={item.clientId}>
              {item.name}
            </option>
          ))}
        </select>
      </div>
      <fieldset className='space-y-3'>
        <legend className='text-sm font-medium text-ink'>
          What they can see
        </legend>
        {(Object.keys(scopeLabels) as Scope[]).map(scope => {
          const implied =
            scope === BASIC && scopes.some(item => item !== BASIC);
          return (
            <label key={scope} className='flex gap-3 text-sm'>
              <input
                type='checkbox'
                className={check}
                checked={implied || scopes.includes(scope)}
                disabled={implied}
                onChange={() => setScopes(current => toggle(current, scope))}
              />
              <span>
                <span className='block font-medium text-ink'>
                  {scopeLabels[scope].title}
                </span>
                <span className='text-ink/65'>{scopeLabels[scope].detail}</span>
              </span>
            </label>
          );
        })}
      </fieldset>
      <fieldset className='space-y-3'>
        <legend className='text-sm font-medium text-ink'>From</legend>
        {accounts.map(account => (
          <label key={account.id} className='flex gap-3 text-sm text-ink'>
            <input
              type='checkbox'
              className={check}
              checked={accountIds.includes(account.id)}
              onChange={() =>
                setAccountIds(current => toggle(current, account.id))
              }
            />
            {accountName(account)} {maskAccount(account.accountNumber)}
          </label>
        ))}
      </fieldset>
      <fieldset>
        <legend className='mb-2 text-sm font-medium text-ink'>For</legend>
        <div className='flex flex-wrap gap-x-6 gap-y-2'>
          {periods.map(period => (
            <label
              key={period.days}
              className='flex items-center gap-2 text-sm text-ink'
            >
              <input
                type='radio'
                name='sharing-period'
                className='h-4 w-4 accent-[#8a6a2f]'
                checked={days === period.days}
                onChange={() => setDays(period.days)}
              />
              {period.label}
            </label>
          ))}
        </div>
      </fieldset>
      <p className='text-sm text-ink/70'>
        They can only read this data. They can&apos;t move your money, and we
        never share your password. You can stop at any time.
      </p>
      {error && <Alert>{error}</Alert>}
      <div className='flex flex-wrap gap-3'>
        <Button type='submit' isLoading={sending}>
          {recipient ? `Share with ${recipient.name}` : 'Share'}
        </Button>
        <Button type='button' variant='outline' onClick={onCancel}>
          Cancel
        </Button>
      </div>
    </form>
  );
}
