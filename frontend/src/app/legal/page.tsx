import type { Metadata } from 'next';
import Link from 'next/link';

export const metadata: Metadata = { title: 'Terms and privacy | Apex Banking' };

export default function LegalPage() {
  return (
    <main className='min-h-screen bg-canvas px-4 py-12 text-ink sm:px-6'>
      <article className='mx-auto max-w-2xl space-y-10'>
        <header>
          <Link
            href='/'
            className='text-sm font-medium text-brass hover:text-ink'
          >
            Apex Banking
          </Link>
          <h1 className='mt-3 text-3xl font-semibold tracking-tight'>
            Terms and privacy
          </h1>
          <p className='mt-3 text-ink/75'>
            Apex is a demonstration. It is not a bank, it does not hold an
            Australian banking licence, and no real money moves.
          </p>
        </header>
        <section id='terms' className='space-y-3'>
          <h2 className='text-xl font-semibold'>Terms of Service</h2>
          <p className='text-ink/75'>
            Use the app to try out everyday banking. Balances, cards, billers
            and payments are all made up. Payments to a BSB, PayID or BPAY
            biller never leave this system, and nobody receives them.
          </p>
          <p className='text-ink/75'>
            Deposits here are not covered by the Financial Claims Scheme, and
            rates and fees are examples, not offers.
          </p>
        </section>
        <section id='privacy' className='space-y-3'>
          <h2 className='text-xl font-semibold'>Privacy Policy</h2>
          <p className='text-ink/75'>
            What you type is stored in the database of whoever runs this copy of
            the app. Please use made-up details: don&apos;t enter a real
            identity document, or a password you use anywhere else.
          </p>
        </section>
      </article>
    </main>
  );
}
