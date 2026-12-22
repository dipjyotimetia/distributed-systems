'use client';

import { useCallback, useEffect, useState } from 'react';
import { Plus, Share2 } from 'lucide-react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import Button from '@/components/ui/Button';
import PageHeader from '@/components/ui/PageHeader';
import { Alert, EmptyState, LoadingPanel } from '@/components/ui/Feedback';
import { AccountsAPI, type Account } from '@/lib/api/accounts';
import {
  accessLabel,
  DataSharingAPI,
  scopeLabels,
  type Consent,
  type DataAccess,
  type Recipient,
} from '@/lib/api/data-sharing';
import {
  accountName,
  formatDate,
  formatDateTime,
  maskAccount,
} from '@/lib/format';
import ShareForm from './ShareForm';

export default function DataSharing() {
  return (
    <ProtectedRoute>
      <AuthenticatedLayout>
        <Sharing />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}

function Sharing() {
  const [consents, setConsents] = useState<Consent[]>();
  const [recipients, setRecipients] = useState<Recipient[]>();
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [error, setError] = useState('');
  const [adding, setAdding] = useState(false);
  const [notice, setNotice] = useState('');

  const load = useCallback(async () => {
    const [mine, listed, owned] = await Promise.allSettled([
      DataSharingAPI.consents(),
      DataSharingAPI.recipients(),
      AccountsAPI.getAccounts(),
    ]);
    if (mine.status === 'fulfilled') setConsents(mine.value);
    else setError((mine.reason as Error).message);
    if (listed.status === 'fulfilled') setRecipients(listed.value);
    if (
      owned.status === 'fulfilled' &&
      owned.value.success &&
      Array.isArray(owned.value.data)
    )
      setAccounts(owned.value.data);
  }, []);

  useEffect(() => {
    queueMicrotask(() => void load());
  }, [load]);

  const active = consents?.filter(consent => consent.status === 'ACTIVE') ?? [];
  const past = consents?.filter(consent => consent.status !== 'ACTIVE') ?? [];
  const canShare = Boolean(recipients?.length && accounts.length);

  function replace(changed: Consent) {
    setConsents(current =>
      current?.map(item => (item.id === changed.id ? changed : item)),
    );
  }

  const start = (
    <Button
      onClick={() => {
        setNotice('');
        setAdding(true);
      }}
    >
      <Plus className='mr-1 h-4 w-4' aria-hidden='true' />
      Share with an app
    </Button>
  );

  return (
    <div className='mx-auto max-w-3xl'>
      <PageHeader
        eyebrow='Privacy'
        title='Data sharing'
        description='See which apps and businesses can read your banking data, what they have looked at, and stop sharing at any time.'
        actions={canShare && !adding && active.length > 0 ? start : undefined}
      />
      <div className='space-y-6'>
        {notice && (
          <p
            role='status'
            className='rounded-2xl border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-900'
          >
            {notice}
          </p>
        )}
        {adding && recipients && (
          <ShareForm
            recipients={recipients}
            accounts={accounts}
            onCancel={() => setAdding(false)}
            onShared={consent => {
              setConsents(current => [consent, ...(current ?? [])]);
              setAdding(false);
              setNotice(
                `You’re now sharing with ${consent.recipient.name} until ${formatDate(consent.expiresAt)}.`,
              );
            }}
          />
        )}
        {error ? (
          <Alert>{error}</Alert>
        ) : !consents ? (
          <LoadingPanel label='Loading data sharing' rows={3} />
        ) : active.length === 0 ? (
          !adding && (
            <EmptyState
              title='You’re not sharing your data'
              icon={<Share2 className='h-5 w-5' aria-hidden='true' />}
              action={canShare ? start : undefined}
            >
              {canShare
                ? 'You can let a budgeting app or a lender read your accounts, for as long as you choose.'
                : 'There are no apps or accounts to share with yet.'}
            </EmptyState>
          )
        ) : (
          <ul className='space-y-4' aria-label='Sharing now'>
            {active.map(consent => (
              <ConsentCard
                key={consent.id}
                consent={consent}
                accounts={accounts}
                onStopped={stopped => {
                  replace(stopped);
                  setNotice(
                    `You’ve stopped sharing with ${stopped.recipient.name}.`,
                  );
                }}
              />
            ))}
          </ul>
        )}
        {past.length > 0 && (
          <section aria-labelledby='past-heading'>
            <h2
              id='past-heading'
              className='mb-3 text-base font-semibold text-ink'
            >
              No longer shared
            </h2>
            <ul className='space-y-4'>
              {past.map(consent => (
                <ConsentCard
                  key={consent.id}
                  consent={consent}
                  accounts={accounts}
                />
              ))}
            </ul>
          </section>
        )}
      </div>
    </div>
  );
}

function ConsentCard({
  consent,
  accounts,
  onStopped,
}: {
  consent: Consent;
  accounts: Account[];
  onStopped?: (consent: Consent) => void;
}) {
  const [confirming, setConfirming] = useState(false);
  const [stopping, setStopping] = useState(false);
  const [error, setError] = useState('');
  const name = consent.recipient.name;
  const active = consent.status === 'ACTIVE';

  async function stop() {
    setError('');
    setStopping(true);
    try {
      onStopped?.(await DataSharingAPI.stop(consent.id));
    } catch (failure) {
      setError((failure as Error).message);
      setStopping(false);
    }
  }

  return (
    <li className='rounded-3xl border border-line bg-surface p-5'>
      <div className='flex flex-wrap items-start justify-between gap-3'>
        <div>
          <h3 className='text-base font-semibold text-ink'>{name}</h3>
          <p className='text-sm text-ink/65'>
            Since {formatDate(consent.createdAt)}
            {active
              ? `, until ${formatDate(consent.expiresAt)}`
              : consent.status === 'REVOKED' && consent.revokedAt
                ? `, stopped by you on ${formatDate(consent.revokedAt)}`
                : `, ended on ${formatDate(consent.expiresAt)}`}
          </p>
        </div>
        {active && !confirming && (
          <Button
            size='sm'
            variant='outline'
            aria-label={`Stop sharing with ${name}`}
            onClick={() => setConfirming(true)}
          >
            Stop sharing
          </Button>
        )}
      </div>
      {confirming && active && (
        <div className='mt-3 flex flex-wrap items-center gap-3 rounded-2xl bg-red-50 px-4 py-3 text-sm text-red-900'>
          <span className='flex-1'>
            {name} will lose access straight away. Ask them if you also want the
            data they already have deleted.
          </span>
          <Button
            size='sm'
            className='bg-red-700 hover:bg-red-800'
            isLoading={stopping}
            onClick={stop}
          >
            Stop now
          </Button>
          <Button
            size='sm'
            variant='outline'
            onClick={() => setConfirming(false)}
          >
            Keep sharing
          </Button>
        </div>
      )}
      {error && <Alert className='mt-3'>{error}</Alert>}
      <dl className='mt-4 grid gap-4 text-sm sm:grid-cols-2'>
        <div>
          <dt className='text-ink/65'>What they can see</dt>
          <dd className='font-medium text-ink'>
            {consent.scopes
              .map(scope => scopeLabels[scope]?.title ?? scope)
              .join(', ')}
          </dd>
        </div>
        <div>
          <dt className='text-ink/65'>Accounts</dt>
          <dd className='font-medium text-ink'>
            {consent.accountIds.map(id => {
              const account = accounts.find(item => item.id === id);
              return (
                <span key={id} className='block'>
                  {account
                    ? `${accountName(account)} ${maskAccount(account.accountNumber)}`
                    : 'A closed account'}
                </span>
              );
            })}
          </dd>
        </div>
      </dl>
      <AccessHistory consentId={consent.id} name={name} />
    </li>
  );
}

const SHOWN = 20;

/** Loaded when opened: most customers only want it when something looks wrong. */
function AccessHistory({
  consentId,
  name,
}: {
  consentId: string;
  name: string;
}) {
  const [accesses, setAccesses] = useState<DataAccess[]>();
  const [error, setError] = useState('');

  async function load() {
    setError('');
    try {
      setAccesses(await DataSharingAPI.accesses(consentId));
    } catch (failure) {
      setError((failure as Error).message);
    }
  }

  return (
    <details
      className='mt-4 border-t border-line pt-3 text-sm'
      onToggle={event => {
        if (event.currentTarget.open) void load();
      }}
    >
      <summary className='cursor-pointer font-medium text-brass hover:text-ink'>
        What {name} has looked at
      </summary>
      {error ? (
        <Alert className='mt-3'>{error}</Alert>
      ) : !accesses ? (
        <p className='mt-3 text-ink/65'>Loading</p>
      ) : accesses.length === 0 ? (
        <p className='mt-3 text-ink/70'>They haven&apos;t looked yet.</p>
      ) : (
        <>
          <ul className='mt-2 divide-y divide-line'>
            {accesses.slice(0, SHOWN).map((access, index) => (
              <li key={index} className='flex justify-between gap-4 py-2'>
                <span className='text-ink'>
                  {accessLabel(access.endpoint)}
                  {access.outcome === 'DENIED' && (
                    <span className='text-red-700'> (refused)</span>
                  )}
                </span>
                <span className='text-ink/65'>
                  {formatDateTime(access.accessedAt)}
                </span>
              </li>
            ))}
          </ul>
          {accesses.length > SHOWN && (
            <p className='mt-2 text-ink/65'>Showing the latest {SHOWN}.</p>
          )}
        </>
      )}
    </details>
  );
}
