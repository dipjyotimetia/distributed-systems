'use client';

import { useCallback, useEffect, useState } from 'react';
import Button from '@/components/ui/Button';
import StatusPill from '@/components/ui/StatusPill';
import MandateForm from '@/components/agent/MandateForm';
import { AccountsAPI, type Account } from '@/lib/api/accounts';
import { agentApi, type Mandate, type MandatePayment } from '@/lib/api/agent';
import type { MandateCreateBody } from '@/lib/mandate-validation';

function PaymentHistory({ mandateId }: { mandateId: string }) {
  const [payments, setPayments] = useState<MandatePayment[]>();
  const [error, setError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    agentApi
      .mandatePayments(mandateId, controller.signal)
      .then(setPayments)
      .catch((failure: unknown) => {
        if (!controller.signal.aborted) {
          setError(
            failure instanceof Error ? failure.message : 'History unavailable.',
          );
        }
      });
    return () => controller.abort();
  }, [mandateId]);

  if (error)
    return (
      <p role='alert' className='text-sm text-red-700'>
        {error}
      </p>
    );
  if (!payments)
    return (
      <p role='status' className='text-sm text-ink/70'>
        Loading payments…
      </p>
    );
  if (payments.length === 0)
    return (
      <p className='text-sm text-ink/70'>No payments under this mandate yet.</p>
    );
  return (
    <ul className='space-y-1 text-sm'>
      {payments.map(payment => (
        <li key={`${payment.transactionId}-${payment.createdAt}`}>
          {payment.amount} to account {payment.toAccountId} · transaction #
          {payment.transactionId} ·{' '}
          {new Date(payment.createdAt).toLocaleString()}
        </li>
      ))}
    </ul>
  );
}

function MandateCard({
  mandate,
  onRevoked,
}: {
  mandate: Mandate;
  onRevoked: () => void;
}) {
  const [confirming, setConfirming] = useState(false);
  const [showPayments, setShowPayments] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  async function revoke() {
    setBusy(true);
    setError('');
    try {
      await agentApi.revokeMandate(mandate.id);
      setConfirming(false);
      onRevoked();
    } catch (failure) {
      setError(
        failure instanceof Error ? failure.message : 'Could not revoke.',
      );
    } finally {
      setBusy(false);
    }
  }

  return (
    <li className='space-y-2 rounded-2xl border border-line bg-surface p-4'>
      <div className='flex flex-wrap items-center justify-between gap-2'>
        <p className='font-medium text-ink'>{mandate.purpose}</p>
        <StatusPill status={mandate.status} />
      </div>
      <dl className='grid gap-x-6 gap-y-1 text-sm sm:grid-cols-2'>
        <div>
          <dt className='inline text-ink/60'>From account </dt>
          <dd className='inline'>{mandate.fromAccountId}</dd>
        </div>
        <div>
          <dt className='inline text-ink/60'>Payees </dt>
          <dd className='inline'>{mandate.payeeAccountIds.join(', ')}</dd>
        </div>
        <div>
          <dt className='inline text-ink/60'>Used </dt>
          <dd className='inline'>
            {mandate.usedAmount} of {mandate.maxTotalAmount} {mandate.currency}
          </dd>
        </div>
        <div>
          <dt className='inline text-ink/60'>Remaining </dt>
          <dd className='inline'>
            {mandate.remainingAmount} {mandate.currency}
          </dd>
        </div>
        <div>
          <dt className='inline text-ink/60'>Uses </dt>
          <dd className='inline'>
            {mandate.usedCount} of {mandate.maxUses}
          </dd>
        </div>
        <div>
          <dt className='inline text-ink/60'>Per payment </dt>
          <dd className='inline'>
            up to {mandate.maxAmountPerPayment} {mandate.currency}
          </dd>
        </div>
        <div>
          <dt className='inline text-ink/60'>Ask me above </dt>
          <dd className='inline'>
            {mandate.stepUpThreshold ? mandate.stepUpThreshold : 'never'}
          </dd>
        </div>
        <div>
          <dt className='inline text-ink/60'>Valid until </dt>
          <dd className='inline'>
            {new Date(mandate.validUntil).toLocaleString()}
          </dd>
        </div>
      </dl>
      <div className='flex flex-wrap gap-2'>
        <Button
          size='sm'
          variant='outline'
          aria-expanded={showPayments}
          onClick={() => setShowPayments(value => !value)}
        >
          {showPayments ? 'Hide payments' : 'Payment history'}
        </Button>
        {mandate.status === 'ACTIVE' && !confirming && (
          <Button
            size='sm'
            variant='outline'
            onClick={() => setConfirming(true)}
          >
            Revoke
          </Button>
        )}
      </div>
      {confirming && (
        <div
          role='alertdialog'
          aria-label='Confirm revoke'
          className='space-y-2 rounded-xl border border-red-200 bg-red-50 p-3'
        >
          <p className='text-sm text-ink'>
            Revoke this mandate? Your AI assistant will no longer be able to pay
            under it. This cannot be undone.
          </p>
          <div className='flex gap-2'>
            <Button size='sm' disabled={busy} onClick={() => void revoke()}>
              Confirm revoke
            </Button>
            <Button
              size='sm'
              variant='outline'
              disabled={busy}
              onClick={() => setConfirming(false)}
            >
              Keep mandate
            </Button>
          </div>
        </div>
      )}
      {error && (
        <p role='alert' className='text-sm text-red-700'>
          {error}
        </p>
      )}
      {showPayments && <PaymentHistory mandateId={mandate.id} />}
    </li>
  );
}

export default function Mandates() {
  const [mandates, setMandates] = useState<Mandate[]>();
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const refresh = useCallback(() => setRevision(value => value + 1), []);

  useEffect(() => {
    const controller = new AbortController();
    agentApi
      .listMandates(controller.signal)
      .then(result => {
        setMandates(result);
        setError('');
      })
      .catch((failure: unknown) => {
        if (!controller.signal.aborted) {
          setError(
            failure instanceof Error
              ? failure.message
              : 'Mandates unavailable.',
          );
        }
      });
    return () => controller.abort();
  }, [revision]);

  useEffect(() => {
    let active = true;
    AccountsAPI.getAccounts()
      .then(response => {
        if (active && response.success && response.data) {
          setAccounts(response.data.filter(item => item.status === 'ACTIVE'));
        }
      })
      .catch(() => undefined);
    return () => {
      active = false;
    };
  }, []);

  async function create(body: MandateCreateBody) {
    await agentApi.createMandate(body);
    refresh();
  }

  return (
    <div className='mx-auto max-w-3xl space-y-6'>
      <MandateForm accounts={accounts} onCreate={create} />
      <section aria-labelledby='mandate-list'>
        <h2 id='mandate-list' className='text-lg font-semibold text-ink'>
          Your mandates
        </h2>
        {error && (
          <p role='alert' className='mt-2 text-red-700'>
            {error}
          </p>
        )}
        {!error && !mandates && (
          <p role='status' className='mt-2 text-sm text-ink/70'>
            Loading mandates…
          </p>
        )}
        {mandates?.length === 0 && (
          <p className='mt-2 text-sm text-ink/70'>
            You have not given your AI assistant any mandates yet.
          </p>
        )}
        <ul className='mt-3 space-y-3'>
          {mandates?.map(mandate => (
            <MandateCard
              key={mandate.id}
              mandate={mandate}
              onRevoked={refresh}
            />
          ))}
        </ul>
      </section>
    </div>
  );
}
