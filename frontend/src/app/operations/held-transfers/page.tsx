'use client';

import ProtectedRoute from '@/components/auth/ProtectedRoute';
import { OPERATIONS_ROLES } from '@/lib/auth/roles';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import PageHeader from '@/components/ui/PageHeader';
import HeldTransfers from '@/components/operations/HeldTransfers';

export default function HeldTransfersPage() {
  return (
    <ProtectedRoute roles={OPERATIONS_ROLES}>
      <AuthenticatedLayout>
        <PageHeader
          eyebrow='Operations'
          title='Held transfers'
          description='Review a held transfer, read the advisory AI review, then release or reject it.'
        />
        <HeldTransfers />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}
