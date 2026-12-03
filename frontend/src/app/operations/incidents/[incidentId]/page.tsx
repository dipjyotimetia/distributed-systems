'use client';

import { use } from 'react';
import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import { IncidentDetail } from '@/components/operations/Incidents';

export default function IncidentPage({
  params,
}: {
  params: Promise<{ incidentId: string }>;
}) {
  const { incidentId } = use(params);
  return (
    <ProtectedRoute>
      <AuthenticatedLayout>
        <IncidentDetail incidentId={decodeURIComponent(incidentId)} />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}
