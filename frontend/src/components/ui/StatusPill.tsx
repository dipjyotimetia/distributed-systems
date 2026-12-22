import React from 'react';

type StatusTone = 'success' | 'warning' | 'danger' | 'neutral' | 'info';

const tones: Record<StatusTone, string> = {
  success: 'bg-emerald-50 text-emerald-800 ring-emerald-600/20',
  warning: 'bg-amber-50 text-amber-900 ring-amber-600/20',
  danger: 'bg-red-50 text-red-800 ring-red-600/20',
  neutral: 'bg-stone-100 text-stone-700 ring-stone-500/20',
  info: 'bg-sky-50 text-sky-900 ring-sky-600/20',
};

const known: Record<string, StatusTone> = {
  ACTIVE: 'success',
  COMPLETED: 'success',
  APPROVED: 'success',
  PENDING: 'warning',
  REVIEW: 'info',
  REJECTED: 'danger',
  HELD: 'info',
  INACTIVE: 'neutral',
  CANCELLED: 'neutral',
  FAILED: 'danger',
  FROZEN: 'info',
  CLOSED: 'neutral',
  DECLINED: 'danger',
  EXECUTED: 'success',
  REFUSED: 'danger',
  AWAITING_CONFIRMATION: 'warning',
  REJECTED_BY_CUSTOMER: 'neutral',
  EXPIRED: 'neutral',
  REVOKED: 'neutral',
  EXHAUSTED: 'neutral',
};

// Plain-language labels where the raw status would read as jargon to a customer.
const labels: Record<string, string> = {
  HELD: 'Under review',
  FAILED: 'Unsuccessful',
};

interface StatusPillProps {
  status: string;
  label?: string;
}

const StatusPill: React.FC<StatusPillProps> = ({ status, label }) => {
  const tone = known[status] ?? 'neutral';
  const text =
    label ??
    labels[status] ??
    status.charAt(0) + status.slice(1).toLowerCase().replaceAll('_', ' ');

  return (
    <span
      className={`inline-flex items-center rounded-full px-2 py-0.5 text-xs font-medium ring-1 ring-inset ${tones[tone]}`}
    >
      {text}
    </span>
  );
};

export default StatusPill;
