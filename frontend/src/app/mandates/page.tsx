'use client';

import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import PageHeader from '@/components/ui/PageHeader';
import Mandates from '@/components/agent/Mandates';

export default function MandatesPage() {
  return (
    <ProtectedRoute>
      <AuthenticatedLayout>
        <PageHeader
          eyebrow='AI assistant'
          title='AI payment mandates'
          description='A mandate lets your AI assistant pay specific accounts within limits you set. You can revoke it at any time.'
        />
        <Mandates />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}
