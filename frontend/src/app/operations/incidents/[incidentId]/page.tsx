'use client';

import { use } from 'react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import { OPERATIONS_ROLES } from '@/lib/auth/roles';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import { IncidentDetail } from '@/components/operations/Incidents';

export default function IncidentPage({
  params,
}: {
  params: Promise<{ incidentId: string }>;
}) {
  const { incidentId } = use(params);
  return (
    <ProtectedRoute roles={OPERATIONS_ROLES}>
      <AuthenticatedLayout>
        <IncidentDetail incidentId={decodeURIComponent(incidentId)} />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}
