'use client';

import React, { useEffect } from 'react';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useAuth } from '@/lib/auth/context';
import { hasAnyRole } from '@/lib/auth/roles';

interface ProtectedRouteProps {
  children: React.ReactNode;
  requireAuth?: boolean;
  redirectTo?: string;
  /** When set, the signed-in user needs at least one of these roles to see the page. */
  roles?: readonly string[];
}

const ProtectedRoute: React.FC<ProtectedRouteProps> = ({
  children,
  requireAuth = true,
  redirectTo = '/login',
  roles,
}) => {
  const { isAuthenticated, isLoading, user } = useAuth();
  const router = useRouter();

  useEffect(() => {
    if (!isLoading) {
      if (requireAuth && !isAuthenticated) {
        router.push(redirectTo);
      } else if (!requireAuth && isAuthenticated) {
        // Redirect authenticated users away from public pages (like login)
        router.push('/dashboard');
      }
    }
  }, [isAuthenticated, isLoading, requireAuth, redirectTo, router]);

  // Show loading spinner while checking authentication
  if (isLoading) {
    return (
      <div className="flex min-h-screen items-center justify-center bg-canvas">
        <div className="text-center" role="status" aria-live="polite">
          <div className="mx-auto h-12 w-12 animate-spin rounded-full border-b-2 border-ink" aria-hidden="true"></div>
          <p className="mt-4 text-ink/70">Loading...</p>
        </div>
      </div>
    );
  }

  // If auth is required and user is not authenticated, don't render children
  if (requireAuth && !isAuthenticated) {
    return null;
  }

  // If auth is not required but user is authenticated, don't render children
  if (!requireAuth && isAuthenticated) {
    return null;
  }

  if (roles && !hasAnyRole(user, roles)) {
    return (
      <div className="flex min-h-screen items-center justify-center bg-canvas px-4">
        <div role="alert" className="max-w-md rounded-3xl border border-line bg-surface p-6 text-center">
          <h1 className="text-xl font-semibold text-ink">Not available</h1>
          <p className="mt-2 text-sm text-ink/70">Your account does not have access to this page.</p>
          <Link href="/dashboard" className="mt-4 inline-block text-sm font-medium text-brass hover:text-ink">
            Back to dashboard
          </Link>
        </div>
      </div>
    );
  }

  return <>{children}</>;
};

export default ProtectedRoute;
