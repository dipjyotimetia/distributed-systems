'use client';

import ProtectedRoute from '@/components/auth/ProtectedRoute';
import AuthenticatedLayout from '@/components/layout/AuthenticatedLayout';
import PageHeader from '@/components/ui/PageHeader';
import AgentPayments from '@/components/agent/AgentPayments';

export default function AgentPaymentsPage() {
  return (
    <ProtectedRoute>
      <AuthenticatedLayout>
        <PageHeader
          eyebrow='AI assistant'
          title='Agent payment approvals'
          description='Payments your AI assistant proposed under a mandate. Larger payments wait here until you approve or decline them.'
        />
        <AgentPayments />
      </AuthenticatedLayout>
    </ProtectedRoute>
  );
}
