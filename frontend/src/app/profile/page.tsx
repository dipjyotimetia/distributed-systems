'use client';

import React, { FormEvent, useState } from 'react';
import Link from 'next/link';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import Button from '@/components/ui/Button';
import Input from '@/components/ui/Input';
import PageHeader from '@/components/ui/PageHeader';
import { Alert } from '@/components/ui/Feedback';
import { bankingRequest } from '@/lib/api/banking-request';
import { useAuth } from '@/lib/auth/context';
import { formatDate } from '@/lib/format';
import type { User } from '@/lib/types/auth';

const states = [
  ['ACT', 'Australian Capital Territory'],
  ['NSW', 'New South Wales'],
  ['NT', 'Northern Territory'],
  ['QLD', 'Queensland'],
  ['SA', 'South Australia'],
  ['TAS', 'Tasmania'],
  ['VIC', 'Victoria'],
  ['WA', 'Western Australia'],
] as const;

/** 0400 000 000 as the +61400000000 the service stores; other numbers go as typed. */
function toInternational(phone: string) {
  const compact = phone.replace(/[\s()-]/g, '');
  return /^0[2-478]\d{8}$/.test(compact) ? `+61${compact.slice(1)}` : compact;
}

function Detail({
  label,
  children,
}: {
  label: string;
  children: React.ReactNode;
}) {
  return (
    <div>
      <dt className='text-sm text-ink/65'>{label}</dt>
      <dd className='mt-0.5 break-words text-sm font-medium text-ink'>
        {children}
      </dd>
    </div>
  );
}

function DetailsForm({ user, onDone }: { user: User; onDone: () => void }) {
  const { refreshToken } = useAuth();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    const text = (name: string) => String(data.get(name) ?? '').trim();
    const address = {
      addressLine1: text('addressLine1') || null,
      locality: text('locality') || null,
      region: text('region') || null,
      postalCode: text('postalCode') || null,
    };
    const hasAddress = Object.values(address).some(Boolean);
    const phone = toInternational(text('phone'));

    if (phone && !/^\+[1-9]\d{7,14}$/.test(phone)) {
      setError(
        'Enter a phone number like 0400 000 000, or start with + for overseas.',
      );
      return;
    }
    if (hasAddress && !Object.values(address).every(Boolean)) {
      setError('Fill in every part of your address, or leave it all blank.');
      return;
    }
    if (address.postalCode && !/^\d{4}$/.test(address.postalCode)) {
      setError('An Australian postcode has 4 digits.');
      return;
    }
    setError('');
    setSaving(true);
    try {
      await bankingRequest('/api/v1/users/profile', {
        method: 'PATCH',
        body: {
          legalName: text('legalName') || null,
          phone: phone || null,
          ...address,
          country: hasAddress ? 'AU' : null,
        },
        fallback: 'Your details could not be saved. Please try again.',
      });
      await refreshToken();
      onDone();
    } catch (failure) {
      setError((failure as Error).message);
    } finally {
      setSaving(false);
    }
  }

  return (
    <form onSubmit={save} className='space-y-5'>
      {error && <Alert>{error}</Alert>}
      <Input
        name='legalName'
        label='Legal name'
        autoComplete='name'
        maxLength={80}
        defaultValue={user.legalName ?? ''}
      />
      <Input
        name='phone'
        label='Mobile'
        type='tel'
        autoComplete='tel'
        placeholder='0400 000 000'
        defaultValue={user.phone ?? ''}
      />
      <Input
        name='addressLine1'
        label='Street address'
        autoComplete='address-line1'
        maxLength={100}
        defaultValue={user.addressLine1 ?? ''}
      />
      <div className='grid gap-5 sm:grid-cols-[2fr_1.3fr_1fr]'>
        <Input
          name='locality'
          label='Suburb'
          autoComplete='address-level2'
          maxLength={80}
          defaultValue={user.locality ?? ''}
        />
        <div className='space-y-1'>
          <label
            htmlFor='profile-region'
            className='block text-sm font-medium text-ink'
          >
            State
          </label>
          <select
            id='profile-region'
            name='region'
            autoComplete='address-level1'
            defaultValue={user.region ?? ''}
            className='block w-full rounded-xl border border-line bg-surface px-3 py-2.5 text-ink shadow-sm focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
          >
            <option value=''>Choose</option>
            {states.map(([code, name]) => (
              <option key={code} value={code} title={name}>
                {code}
              </option>
            ))}
          </select>
        </div>
        <Input
          name='postalCode'
          label='Postcode'
          inputMode='numeric'
          autoComplete='postal-code'
          maxLength={4}
          defaultValue={user.postalCode ?? ''}
        />
      </div>
      <div className='flex gap-3'>
        <Button type='submit' isLoading={saving}>
          Save details
        </Button>
        <Button type='button' variant='outline' onClick={onDone}>
          Cancel
        </Button>
      </div>
    </form>
  );
}

const ProfilePage: React.FC = () => {
  const { user } = useAuth();
  const [editing, setEditing] = useState(false);
  const missing = <span className='font-normal text-ink/60'>Not added</span>;

  return (
    <ProtectedRoute requireAuth={true}>
      <AuthenticatedLayout>
        <div className='mx-auto max-w-3xl'>
          <PageHeader
            eyebrow='Profile'
            title='Your details'
            description='Keep these up to date so we can reach you.'
          />

          {user && (
            <div className='space-y-6'>
              <section
                aria-labelledby='personal-heading'
                className='rounded-3xl border border-line bg-surface p-6'
              >
                <div className='mb-5 flex items-center justify-between gap-3'>
                  <h2
                    id='personal-heading'
                    className='text-lg font-semibold text-ink'
                  >
                    Personal details
                  </h2>
                  {!editing && (
                    <Button
                      size='sm'
                      variant='outline'
                      onClick={() => setEditing(true)}
                    >
                      Edit
                    </Button>
                  )}
                </div>
                {editing ? (
                  <DetailsForm user={user} onDone={() => setEditing(false)} />
                ) : (
                  <dl className='grid gap-5 sm:grid-cols-2'>
                    <Detail label='Legal name'>
                      {user.legalName || missing}
                    </Detail>
                    <Detail label='Mobile'>{user.phone || missing}</Detail>
                    <Detail label='Home address'>
                      {user.addressLine1 ? (
                        <>
                          {user.addressLine1}
                          <br />
                          {[user.locality, user.region, user.postalCode]
                            .filter(Boolean)
                            .join(' ')}
                        </>
                      ) : (
                        missing
                      )}
                    </Detail>
                    <Detail label='Email'>{user.email}</Detail>
                  </dl>
                )}
              </section>

              <section
                aria-labelledby='signin-heading'
                className='rounded-3xl border border-line bg-surface p-6'
              >
                <h2
                  id='signin-heading'
                  className='mb-5 text-lg font-semibold text-ink'
                >
                  Your Apex login
                </h2>
                <dl className='grid gap-5 sm:grid-cols-3'>
                  <Detail label='Username'>{user.username}</Detail>
                  <Detail label='Customer number'>{user.id}</Detail>
                  <Detail label='Customer since'>
                    {formatDate(user.createdAt)}
                  </Detail>
                </dl>
              </section>

              <p className='text-sm text-ink/70'>
                Need a card?{' '}
                <Link
                  href='/kyc'
                  className='font-medium text-brass hover:text-ink'
                >
                  Check your identity status
                </Link>
              </p>
            </div>
          )}
        </div>
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
};

export default ProfilePage;
