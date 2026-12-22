'use client';

import { FormEvent, useEffect, useState } from 'react';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import Button from '@/components/ui/Button';
import Input from '@/components/ui/Input';
import PageHeader from '@/components/ui/PageHeader';
import StatusPill from '@/components/ui/StatusPill';
import { apiFetch } from '@/lib/api/fetch';

const documents = {
  PASSPORT: {
    label: 'Australian passport',
    number: 'Passport number',
    hint: 'Two letters and seven numbers, like PA1234567. Older passports have one letter.',
  },
  LICENCE: {
    label: 'Driver licence',
    number: 'Licence number',
    hint: 'The licence number on the front of your card, not the card number.',
  },
  MEDICARE: {
    label: 'Medicare card',
    number: 'Medicare card number',
    hint: 'All 10 digits, without your reference number.',
  },
} as const;
type DocumentType = keyof typeof documents;

/**
 * The reference kyc-service screens: an issuing-country code and the document number. A passport
 * number already starts with letters; the others are numbers only, so they get AU in front.
 */
function documentReference(type: DocumentType, value: string) {
  const compact = value.replace(/[\s-]/g, '').toUpperCase();
  return type === 'PASSPORT' ? compact : `AU${compact}`;
}

const explanations: Record<string, string> = {
  NONE: 'We need to check who you are before you can get a card.',
  PENDING:
    'We’re checking your details. This is usually quick, but some checks go to our team.',
  REVIEW: 'One of our team is reviewing your details.',
  APPROVED: 'Your identity is confirmed. There is nothing else to do.',
  REJECTED: 'We couldn’t confirm your identity with those details.',
};

const statusLabels: Record<string, string> = {
  NONE: 'Not started',
  REVIEW: 'With our team',
  REJECTED: 'Not confirmed',
};

type LatestCase = {
  fullName?: string;
  documentReference?: string;
  status?: string;
};

export default function KycPage() {
  return (
    <ProtectedRoute>
      <AuthenticatedLayout>
        <Form />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}

function Form() {
  const [status, setStatus] = useState('');
  const [latest, setLatest] = useState<LatestCase | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const [submitting, setSubmitting] = useState(false);
  const [documentType, setDocumentType] = useState<DocumentType>('PASSPORT');
  const current = documents[documentType];
  // Once a check is under way or approved there is nothing more to submit.
  const canApply = status === 'NONE' || status === 'REJECTED';

  useEffect(() => {
    let active = true;

    async function load() {
      try {
        const response = await apiFetch('/api/v1/kyc');
        const body = await response.json().catch(() => ({}));
        if (!active) return;
        if (!response.ok) setError(body.message || 'Could not read KYC status');
        else {
          setStatus(body.status || 'NONE');
          setLatest(body.latest ?? null);
        }
      } catch {
        if (active) setError('Could not read KYC status');
      } finally {
        if (active) setLoading(false);
      }
    }

    void load();
    return () => {
      active = false;
    };
  }, []);

  async function refresh() {
    setError('');
    setLoading(true);
    try {
      const response = await apiFetch('/api/v1/kyc');
      const body = await response.json().catch(() => ({}));
      if (!response.ok) setError(body.message || 'Could not read KYC status');
      else {
        setStatus(body.status || 'NONE');
        setLatest(body.latest ?? null);
      }
    } catch {
      setError('Could not read KYC status');
    } finally {
      setLoading(false);
    }
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    setError('');
    setSubmitting(true);
    try {
      const response = await apiFetch('/api/v1/kyc', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({
          fullName: data.get('fullName'),
          documentReference: documentReference(
            documentType,
            String(data.get('documentNumber') ?? ''),
          ),
        }),
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok) setError(body.message || 'Application failed');
      else {
        setStatus(body.status || 'PENDING');
        setLatest(body);
      }
    } catch {
      setError('Application failed');
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <form onSubmit={submit} className='mx-auto max-w-lg space-y-4'>
      <PageHeader
        eyebrow='Identity'
        title='Identity check'
        description='Australian banks must confirm who you are. Use one current Australian document.'
      />
      <div className='rounded-2xl border border-line bg-surface px-4 py-3 text-sm text-ink'>
        {loading ? (
          <p role='status'>Loading identity status...</p>
        ) : (
          <div className='flex flex-wrap items-center gap-3'>
            <span>Status</span>
            <StatusPill
              status={status || 'NONE'}
              label={statusLabels[status || 'NONE']}
            />
          </div>
        )}
        {!loading && explanations[status || 'NONE'] && (
          <p className='mt-2 text-ink/70'>{explanations[status || 'NONE']}</p>
        )}
        {latest?.fullName && (
          <p className='mt-2 text-ink/70'>
            {latest.fullName} · {latest.documentReference}
          </p>
        )}
      </div>
      {error && (
        <p role='alert' className='text-sm text-red-700'>
          {error}
        </p>
      )}
      {canApply && (
        <>
          <Input
            name='fullName'
            label='Full name'
            helperText='As it appears on your document.'
            required
          />
          <div className='space-y-1'>
            <label
              htmlFor='document-type'
              className='block text-sm font-medium text-ink'
            >
              Document
            </label>
            <select
              id='document-type'
              value={documentType}
              onChange={event =>
                setDocumentType(event.target.value as DocumentType)
              }
              className='block w-full rounded-xl border border-line bg-surface px-3 py-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
            >
              {Object.entries(documents).map(([value, item]) => (
                <option key={value} value={value}>
                  {item.label}
                </option>
              ))}
            </select>
          </div>
          <Input
            key={documentType}
            name='documentNumber'
            label={current.number}
            helperText={current.hint}
            autoComplete='off'
            maxLength={16}
            required
          />
          <p className='text-sm text-ink/70'>
            This is a demonstration bank. Make up a number; don&apos;t enter a
            real document.
          </p>
        </>
      )}
      <div className='flex gap-3'>
        {canApply && (
          <Button type='submit' isLoading={submitting}>
            Submit
          </Button>
        )}
        <Button
          type='button'
          variant='outline'
          onClick={refresh}
          isLoading={loading && !submitting}
        >
          Refresh status
        </Button>
      </div>
    </form>
  );
}
