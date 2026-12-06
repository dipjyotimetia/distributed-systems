'use client';

import { useEffect } from 'react';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useAuth } from '@/lib/auth/context';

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
      <div className="flex min-h-screen items-center justify-center bg-canvas">
        <div className="text-center" role="status" aria-live="polite">
          <div className="mx-auto h-12 w-12 animate-spin rounded-full border-b-2 border-ink" aria-hidden="true"></div>
          <p className="mt-4 text-ink/70">Loading...</p>
        </div>
      </div>
    );
  }

  return (
    <main className="min-h-screen bg-canvas text-ink">
      <div className="mx-auto grid min-h-screen max-w-6xl items-center gap-10 px-4 py-12 sm:px-6 lg:px-8">
        <section>
          <div className="mb-8 flex h-12 w-12 items-center justify-center rounded-full bg-ink text-lg font-semibold text-canvas">
            A
          </div>
          <p className="text-xs font-medium uppercase tracking-[0.2em] text-brass">Private banking</p>
          <h1 className="mt-3 max-w-xl text-5xl font-semibold tracking-tight text-ink sm:text-6xl">
            Apex Banking
          </h1>
          <p className="mt-5 max-w-xl text-lg text-ink/70">
            Customer accounts, transfers, and assistant workflows in one banking experience.
          </p>
          <div className="mt-8 flex flex-col gap-3 sm:flex-row">
            <Link
              href="/login"
              className="inline-flex items-center justify-center rounded-full bg-ink px-5 py-3 text-base font-medium text-canvas hover:bg-[#24362f] focus:outline-none focus-visible:ring-2 focus-visible:ring-brass focus-visible:ring-offset-2"
            >
              Sign in
            </Link>
            <Link
              href="/register"
              className="inline-flex items-center justify-center rounded-full border border-line bg-surface px-5 py-3 text-base font-medium text-ink hover:bg-[#f6f1e6] focus:outline-none focus-visible:ring-2 focus-visible:ring-brass focus-visible:ring-offset-2"
            >
              Open account
            </Link>
          </div>
        </section>

      </div>
    </main>
  );
}
