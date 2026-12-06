'use client';

import ProtectedRoute from '@/components/auth/ProtectedRoute';
import { OPERATIONS_ROLES } from '@/lib/auth/roles';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import PageHeader from '@/components/ui/PageHeader';
import { IncidentList } from '@/components/operations/Incidents';

export default function IncidentsPage() {
  return (
    <ProtectedRoute roles={OPERATIONS_ROLES}>
      <AuthenticatedLayout>
        <PageHeader
          eyebrow='Operations'
          title='Incidents'
          description='Alerts with an AI-prepared brief. The brief is a starting point for the on-call engineer, not a diagnosis.'
        />
        <IncidentList />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}
