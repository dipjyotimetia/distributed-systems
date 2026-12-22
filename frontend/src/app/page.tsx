'use client';

import { useEffect } from 'react';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { ChartPie, CreditCard, PiggyBank, Send } from 'lucide-react';
import { useAuth } from '@/lib/auth/context';

const examples = [
  ['Sam Taylor', 'PayID', '−$45.00'],
  ['Southern Light Energy', 'BPAY', '−$184.35'],
  ['Pay', 'Deposit', '+$2,150.00'],
] as const;

const features = [
  {
    icon: Send,
    title: 'Pay your way',
    text: 'Save people and billers once, then pay by BSB and account number, PayID or BPAY.',
  },
  {
    icon: PiggyBank,
    title: 'Save and invest',
    text: 'Open savings and investment accounts in minutes, with rates and fees shown up front.',
  },
  {
    icon: CreditCard,
    title: 'Control your card',
    text: 'Get a virtual debit card and freeze it the moment something looks wrong.',
  },
  {
    icon: ChartPie,
    title: 'See your spending',
    text: 'Every payment is sorted into categories, month by month.',
  },
];

export default function Home() {
  const { isAuthenticated, isLoading } = useAuth();
  const router = useRouter();

  useEffect(() => {
    if (!isLoading && isAuthenticated) {
      router.push('/dashboard');
    }
  }, [isAuthenticated, isLoading, router]);

  if (isLoading || isAuthenticated) {
    return (
      <div className='flex min-h-screen items-center justify-center bg-canvas'>
        <div className='text-center' role='status' aria-live='polite'>
          <div
            className='mx-auto h-12 w-12 animate-spin rounded-full border-b-2 border-ink'
            aria-hidden='true'
          ></div>
          <p className='mt-4 text-ink/70'>Loading...</p>
        </div>
      </div>
    );
  }

  const primary =
    'inline-flex items-center justify-center rounded-full bg-ink px-5 py-3 text-base font-medium text-canvas hover:bg-[#24362f] focus:outline-none focus-visible:ring-2 focus-visible:ring-brass focus-visible:ring-offset-2';

  return (
    <div className='min-h-screen bg-canvas text-ink'>
      <header className='mx-auto flex max-w-6xl items-center justify-between px-4 py-5 sm:px-6 lg:px-8'>
        <p className='flex items-center gap-3 text-lg font-semibold tracking-tight'>
          <span
            className='flex h-9 w-9 items-center justify-center rounded-full bg-ink text-sm text-[#d7b56a]'
            aria-hidden='true'
          >
            A
          </span>
          Apex Banking
        </p>
        <Link
          href='/login'
          className='rounded-full border border-line bg-surface px-5 py-2 text-sm font-medium hover:bg-[#f6f1e6] focus:outline-none focus-visible:ring-2 focus-visible:ring-brass'
        >
          Sign in
        </Link>
      </header>

      <main>
        <section className='mx-auto grid max-w-6xl items-center gap-12 px-4 py-14 sm:px-6 lg:grid-cols-[1.15fr_1fr] lg:px-8 lg:py-20'>
          <div>
            <h1 className='max-w-xl text-4xl font-semibold tracking-tight sm:text-6xl'>
              Everyday banking, made for Australia
            </h1>
            <p className='mt-5 max-w-xl text-lg text-ink/75'>
              Pay anyone by BSB or PayID, clear bills with BPAY, and see where
              your money goes.
            </p>
            <div className='mt-8'>
              <Link href='/register' className={primary}>
                Open an account
              </Link>
            </div>
          </div>
          <div
            aria-hidden='true'
            className='mx-auto w-full max-w-sm rounded-3xl bg-ink p-6 text-canvas'
          >
            <p className='text-sm text-canvas/70'>Everyday account</p>
            <p className='money mt-1 text-4xl font-semibold tracking-tight'>
              $2,418.60
            </p>
            <ul className='mt-6 divide-y divide-white/10 text-sm'>
              {examples.map(([name, kind, amount]) => (
                <li key={name} className='flex justify-between gap-4 py-3'>
                  <span>
                    {name}
                    <span className='block text-xs text-canvas/65'>{kind}</span>
                  </span>
                  <span className='money font-medium'>{amount}</span>
                </li>
              ))}
            </ul>
          </div>
        </section>

        <section
          aria-labelledby='features-heading'
          className='border-y border-line bg-surface'
        >
          <div className='mx-auto max-w-6xl px-4 py-14 sm:px-6 lg:px-8'>
            <h2
              id='features-heading'
              className='text-2xl font-semibold tracking-tight'
            >
              What you can do
            </h2>
            <ul className='mt-8 grid gap-x-10 gap-y-8 sm:grid-cols-2 lg:grid-cols-4'>
              {features.map(({ icon: Icon, title, text }) => (
                <li key={title}>
                  <Icon className='h-6 w-6 text-brass' aria-hidden='true' />
                  <h3 className='mt-3 font-semibold'>{title}</h3>
                  <p className='mt-1 text-sm text-ink/75'>{text}</p>
                </li>
              ))}
            </ul>
          </div>
        </section>
      </main>

      <footer className='mx-auto max-w-6xl px-4 py-8 text-sm text-ink/70 sm:px-6 lg:px-8'>
        Apex is a demonstration, not a bank. No real money moves.{' '}
        <Link href='/legal' className='font-medium text-brass hover:text-ink'>
          Terms and privacy
        </Link>
      </footer>
    </div>
  );
}
