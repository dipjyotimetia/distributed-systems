import React from 'react';
import { CircleAlert, Info } from 'lucide-react';

/** Grey placeholder blocks shown while a panel loads, so the layout does not jump. */
export function Skeleton({ className = '' }: { className?: string }) {
  return (
    <div
      className={`animate-pulse rounded-xl bg-[#ebe3d2] ${className}`}
      aria-hidden='true'
    />
  );
}

/** A loading region announced once to screen readers, with skeleton rows for sighted users. */
export function LoadingPanel({
  label,
  rows = 3,
}: {
  label: string;
  rows?: number;
}) {
  return (
    <div role='status' aria-live='polite' className='space-y-3'>
      <span className='sr-only'>{label}</span>
      {Array.from({ length: rows }, (_, index) => (
        <div key={index} className='flex items-center gap-3'>
          <Skeleton className='h-10 w-10 rounded-full' />
          <div className='flex-1 space-y-2'>
            <Skeleton className='h-3 w-2/5' />
            <Skeleton className='h-3 w-1/4' />
          </div>
          <Skeleton className='h-4 w-16' />
        </div>
      ))}
    </div>
  );
}

export function Alert({
  title,
  children,
  tone = 'error',
  className = '',
}: {
  title?: string;
  children: React.ReactNode;
  tone?: 'error' | 'info';
  className?: string;
}) {
  const Icon = tone === 'error' ? CircleAlert : Info;
  const styles =
    tone === 'error'
      ? 'border-red-200 bg-red-50 text-red-800'
      : 'border-sky-200 bg-sky-50 text-sky-900';
  return (
    <div
      role={tone === 'error' ? 'alert' : 'note'}
      className={`flex gap-3 rounded-2xl border px-4 py-3 text-sm ${styles} ${className}`}
    >
      <Icon className='mt-0.5 h-4 w-4 shrink-0' aria-hidden='true' />
      <div>
        {title && <p className='font-medium'>{title}</p>}
        <div className={title ? 'mt-1' : ''}>{children}</div>
      </div>
    </div>
  );
}

export function EmptyState({
  title,
  children,
  action,
  icon,
}: {
  title: string;
  children?: React.ReactNode;
  action?: React.ReactNode;
  icon?: React.ReactNode;
}) {
  return (
    <div className='rounded-3xl border border-dashed border-line bg-surface px-6 py-12 text-center'>
      {icon && (
        <div className='mx-auto mb-3 flex h-12 w-12 items-center justify-center rounded-full bg-[#f1ead9] text-ink/70'>
          {icon}
        </div>
      )}
      <h3 className='text-base font-semibold text-ink'>{title}</h3>
      {children && (
        <p className='mx-auto mt-2 max-w-sm text-sm text-ink/70'>{children}</p>
      )}
      {action && <div className='mt-5 flex justify-center'>{action}</div>}
    </div>
  );
}
