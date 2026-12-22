'use client';

import { useCallback, useEffect, useState } from 'react';
import Link from 'next/link';
import {
  ArrowLeftRight,
  AtSign,
  Landmark,
  Plus,
  ReceiptText,
  Trash2,
  UsersRound,
  type LucideIcon,
} from 'lucide-react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import Button from '@/components/ui/Button';
import PageHeader from '@/components/ui/PageHeader';
import { Alert, EmptyState, LoadingPanel } from '@/components/ui/Feedback';
import { isCreditCard } from '@/lib/format';
import { AccountsAPI, type Account } from '@/lib/api/accounts';
import {
  PayeesAPI,
  railLabels,
  type Payee,
  type ScheduledPayment,
} from '@/lib/api/payees';
import AddPayee from './AddPayee';
import PayPayee from './PayPayee';
import ScheduledPayments from './ScheduledPayments';

const railIcons: Record<Payee['rail'], LucideIcon> = {
  ACCOUNT: Landmark,
  PAYID: AtSign,
  BPAY: ReceiptText,
};

type Panel = { show: 'add' } | { show: 'pay'; payee: Payee } | undefined;

export default function PaymentsHub(props: {
  fromAccountId?: number;
  clearingEnabled?: boolean;
}) {
  return (
    <ProtectedRoute>
      <AuthenticatedLayout>
        <Hub {...props} />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}

function Hub({
  fromAccountId,
  clearingEnabled = false,
}: {
  fromAccountId?: number;
  clearingEnabled?: boolean;
}) {
  const [accounts, setAccounts] = useState<Account[]>();
  const [payees, setPayees] = useState<Payee[]>();
  const [accountsError, setAccountsError] = useState('');
  const [payeesError, setPayeesError] = useState('');
  const [removing, setRemoving] = useState<string>();
  const [removeError, setRemoveError] = useState('');
  const [panel, setPanel] = useState<Panel>();
  const [scheduled, setScheduled] = useState<ScheduledPayment[]>();
  const [scheduledError, setScheduledError] = useState('');

  const loadScheduled = useCallback(async () => {
    try {
      setScheduled(await PayeesAPI.scheduled());
      setScheduledError('');
    } catch (failure) {
      setScheduledError((failure as Error).message);
    }
  }, []);

  const loadAccounts = useCallback(async () => {
    const response = await AccountsAPI.getAccounts();
    if (response.success && Array.isArray(response.data)) {
      setAccounts(
        response.data
          .filter(
            account =>
              account.currency === 'AUD' &&
              account.status === 'ACTIVE' &&
              !isCreditCard(account),
          )
          // Everyday accounts first, because that is what people usually pay from.
          .sort(
            (a, b) =>
              Number(b.accountType === 'CHECKING') -
              Number(a.accountType === 'CHECKING'),
          ),
      );
      setAccountsError('');
    } else setAccountsError('Your accounts could not be loaded.');
  }, []);

  useEffect(() => {
    let active = true;
    queueMicrotask(() => {
      if (!active) return;
      void loadAccounts();
      void loadScheduled();
    });
    PayeesAPI.list().then(
      list => {
        if (active) setPayees(list);
      },
      (failure: Error) => {
        if (active) setPayeesError(failure.message);
      },
    );
    return () => {
      active = false;
    };
  }, [loadAccounts, loadScheduled]);

  async function remove(payee: Payee) {
    setRemoveError('');
    try {
      await PayeesAPI.remove(payee.id);
      setPayees(current => current?.filter(item => item.id !== payee.id));
      setPanel(current =>
        current?.show === 'pay' && current.payee.id === payee.id
          ? undefined
          : current,
      );
      setRemoving(undefined);
    } catch (failure) {
      setRemoveError((failure as Error).message);
    }
  }

  return (
    <div className='mx-auto max-w-5xl'>
      <PageHeader
        eyebrow='Payments'
        title='Pay someone'
        description='Pay a person or business by BSB and account number or PayID, or pay a bill with BPAY. Pay now, on a date you choose, or on repeat.'
        actions={
          <Link
            href={
              fromAccountId
                ? `/accounts/${fromAccountId}/transfer`
                : '/accounts'
            }
            className='inline-flex items-center gap-2 rounded-full border border-line bg-surface px-4 py-2 text-sm font-medium text-ink hover:bg-[#f6f1e6] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
          >
            <ArrowLeftRight className='h-4 w-4' aria-hidden='true' />
            Transfer between my accounts
          </Link>
        }
      />

      <div className='grid items-start gap-6 lg:grid-cols-[1fr_1.1fr]'>
        <div className='min-w-0 space-y-6'>
          <section
            aria-labelledby='payees-heading'
            className='min-w-0 rounded-3xl border border-line bg-surface p-5'
          >
            <div className='mb-3 flex items-center justify-between'>
              <h2
                id='payees-heading'
                className='text-base font-semibold text-ink'
              >
                Your payees
              </h2>
              <Button
                size='sm'
                variant='outline'
                onClick={() => setPanel({ show: 'add' })}
              >
                <Plus className='mr-1 h-4 w-4' aria-hidden='true' />
                Add payee
              </Button>
            </div>
            {removeError && <Alert className='mb-3'>{removeError}</Alert>}
            {payeesError ? (
              <Alert>{payeesError}</Alert>
            ) : !payees ? (
              <LoadingPanel label='Loading payees' rows={3} />
            ) : payees.length === 0 ? (
              <p className='py-8 text-center text-sm text-ink/70'>
                No payees yet. People and billers you add are saved here.
              </p>
            ) : (
              <ul className='space-y-1'>
                {payees.map(payee => {
                  const Icon = railIcons[payee.rail];
                  const selected =
                    panel?.show === 'pay' && panel.payee.id === payee.id;
                  return (
                    <li key={payee.id}>
                      <div
                        className={`flex items-center rounded-2xl ${selected ? 'bg-[#f1ead9]' : 'hover:bg-[#f6f1e6]'}`}
                      >
                        <button
                          type='button'
                          aria-pressed={selected}
                          onClick={() => setPanel({ show: 'pay', payee })}
                          className='flex min-w-0 flex-1 items-center gap-3 rounded-2xl px-3 py-3 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
                        >
                          <span
                            className='flex h-10 w-10 shrink-0 items-center justify-center rounded-full bg-ink text-[#d7b56a]'
                            aria-hidden='true'
                          >
                            <Icon
                              className='h-[18px] w-[18px]'
                              strokeWidth={1.8}
                            />
                          </span>
                          <span className='min-w-0'>
                            <span className='block truncate text-sm font-semibold text-ink'>
                              {payee.name}
                            </span>
                            <span className='block truncate text-xs text-ink/65'>
                              {railLabels[payee.rail]} · {payee.destination}
                            </span>
                          </span>
                        </button>
                        <button
                          type='button'
                          aria-label={`Remove ${payee.name}`}
                          onClick={() => {
                            setRemoveError('');
                            setRemoving(payee.id);
                          }}
                          className='mr-2 rounded-full p-2 text-ink/60 hover:bg-white hover:text-red-700 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brass'
                        >
                          <Trash2 className='h-4 w-4' aria-hidden='true' />
                        </button>
                      </div>
                      {removing === payee.id && (
                        <div className='mx-3 mb-2 flex flex-wrap items-center gap-3 rounded-2xl bg-red-50 px-4 py-3 text-sm text-red-900'>
                          <span className='flex-1'>
                            Remove {payee.name} from your payees?
                          </span>
                          <Button
                            size='sm'
                            className='bg-red-700 hover:bg-red-800'
                            onClick={() => remove(payee)}
                          >
                            Remove
                          </Button>
                          <Button
                            size='sm'
                            variant='outline'
                            onClick={() => setRemoving(undefined)}
                          >
                            Keep
                          </Button>
                        </div>
                      )}
                    </li>
                  );
                })}
              </ul>
            )}
          </section>
          <ScheduledPayments
            payments={scheduled}
            error={scheduledError}
            onChanged={() => void loadScheduled()}
          />
        </div>

        <div className='min-w-0 space-y-4'>
          {accountsError && <Alert>{accountsError}</Alert>}
          {panel?.show === 'add' ? (
            <AddPayee
              onCancel={() => setPanel(undefined)}
              onAdded={payee => {
                setPayees(current =>
                  [...(current ?? []), payee].sort((a, b) =>
                    a.name.localeCompare(b.name),
                  ),
                );
                setPanel({ show: 'pay', payee });
              }}
            />
          ) : panel?.show === 'pay' && accounts ? (
            <PayPayee
              key={panel.payee.id}
              payee={panel.payee}
              accounts={accounts}
              fromAccountId={fromAccountId}
              onPaid={() => void loadAccounts()}
              onScheduled={() => void loadScheduled()}
              onDone={() => setPanel(undefined)}
            />
          ) : (
            <EmptyState
              title='Who would you like to pay?'
              icon={<UsersRound className='h-5 w-5' aria-hidden='true' />}
              action={
                <Button onClick={() => setPanel({ show: 'add' })}>
                  Pay someone new
                </Button>
              }
            >
              Choose one of your payees, or add someone new.
            </EmptyState>
          )}
          {clearingEnabled && (
            <p className='text-sm text-ink/70'>
              This environment also runs the clearing overlay.{' '}
              <Link
                href='/payments/clearing'
                className='font-medium text-brass hover:text-ink'
              >
                Send a clearing payment
              </Link>
            </p>
          )}
        </div>
      </div>
    </div>
  );
}
