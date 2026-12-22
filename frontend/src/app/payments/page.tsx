import { connection } from 'next/server';
import PaymentsHub from '@/components/payments/PaymentsHub';

export default async function PaymentsPage({
  searchParams,
}: {
  searchParams: Promise<{ from?: string | string[] }>;
}) {
  await connection();
  const { from } = await searchParams;
  return (
    <PaymentsHub
      fromAccountId={
        typeof from === 'string' && /^\d+$/.test(from)
          ? Number(from)
          : undefined
      }
      clearingEnabled={process.env.OUTBOUND_PAYMENTS_ENABLED === 'true'}
    />
  );
}
