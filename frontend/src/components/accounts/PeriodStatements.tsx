'use client';

import { FormEvent, useEffect, useState } from 'react';
import { FileText } from 'lucide-react';
import Button from '@/components/ui/Button';
import Input from '@/components/ui/Input';
import { Alert } from '@/components/ui/Feedback';
import { bankMidnight, bankToday, formatDate } from '@/lib/format';
import {
  Configuration,
  ExactAccountsApi,
  type StatementJob,
} from '@/gen/openapi/accounts/src';

const client = new ExactAccountsApi(new Configuration({ basePath: '' }));
const DATES = 'dates';

/** The first day of the month `offset` months from the one `date` is in, as "2026-11-01". */
function monthStart(date: string, offset = 0) {
  const [year, month] = date.split('-').map(Number);
  return new Date(Date.UTC(year, month - 1 + offset, 1))
    .toISOString()
    .slice(0, 10);
}

function monthName(first: string) {
  const [year, month] = first.split('-').map(Number);
  return new Date(year, month - 1, 1).toLocaleDateString('en-AU', {
    month: 'long',
    year: 'numeric',
  });
}

/** This month so far, then up to 12 earlier months that have any recorded postings. */
export function statementMonths(coverageStart: Date, now: Date = new Date()) {
  const today = bankToday(now);
  const months = [];
  for (let back = 0; back <= 12; back++) {
    const first = monthStart(today, -back);
    if (bankMidnight(monthStart(today, 1 - back)) <= coverageStart) break;
    months.push({
      value: first,
      label: back === 0 ? `${monthName(first)} so far` : monthName(first),
    });
  }
  return months;
}

/** A statement for a month or chosen dates, prepared by the bank and then downloaded as a PDF. */
export default function PeriodStatements({ accountId }: { accountId: number }) {
  const [coverageStart, setCoverageStart] = useState<Date>();
  const [choice, setChoice] = useState(monthStart(bankToday()));
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [job, setJob] = useState<StatementJob>();
  const [failure, setFailure] = useState('');
  const [busy, setBusy] = useState(false);
  const jobId = job?.id;
  const status = job?.status;

  useEffect(() => {
    const controller = new AbortController();
    void client
      .getExactBalances(
        { accountId },
        { signal: controller.signal, cache: 'no-store' },
      )
      .then(balances => {
        if (balances.postingCoverageStart)
          setCoverageStart(new Date(balances.postingCoverageStart));
      })
      .catch(() => {
        if (!controller.signal.aborted)
          setFailure('Statements are not available right now.');
      });
    return () => controller.abort();
  }, [accountId]);

  useEffect(() => {
    if (!jobId || status !== 'QUEUED') return;
    const controller = new AbortController();
    const timer = setInterval(() => {
      void client
        .getPeriodStatement(
          { accountId, jobId },
          { signal: controller.signal, cache: 'no-store' },
        )
        .then(next => {
          setJob(next);
          setFailure('');
        })
        .catch(() => {
          if (!controller.signal.aborted)
            setFailure('We couldn’t check on your statement. Still trying.');
        });
    }, 2000);
    return () => {
      clearInterval(timer);
      controller.abort();
    };
  }, [accountId, jobId, status]);

  function period() {
    const now = new Date();
    let start: Date;
    let end: Date;
    if (choice === DATES) {
      if (!from || !to || from > to || to > bankToday(now)) return undefined;
      start = bankMidnight(from);
      const next = new Date(Date.parse(`${to}T00:00:00Z`) + 86_400_000);
      end = bankMidnight(next.toISOString().slice(0, 10));
    } else {
      start = bankMidnight(choice);
      end = bankMidnight(monthStart(choice, 1));
    }
    if (coverageStart && start < coverageStart) start = coverageStart;
    // A minute's margin, because this device's clock may run ahead of the bank's.
    const latest = new Date(now.getTime() - 60_000);
    if (end > latest) end = latest;
    return start < end ? { start, end } : undefined;
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const statementPeriod = period();
    if (!statementPeriod) {
      setFailure(
        choice === DATES
          ? 'Choose a first and last day, up to today.'
          : 'There is nothing to show for this period yet.',
      );
      return;
    }
    setBusy(true);
    setFailure('');
    try {
      setJob(
        await client.createPeriodStatement({
          accountId,
          statementPeriod: {
            start: statementPeriod.start.toISOString(),
            end: statementPeriod.end.toISOString(),
          },
        }),
      );
    } catch {
      setFailure('We couldn’t prepare that statement. Please try again.');
    } finally {
      setBusy(false);
    }
  }

  const base = `/api/v2/accounts/${accountId}/statement-jobs/${jobId}`;
  const waiting = busy || status === 'QUEUED';

  return (
    <section
      aria-labelledby='statements-heading'
      className='space-y-4 rounded-3xl border border-line bg-surface p-5'
    >
      <div>
        <h2 id='statements-heading' className='text-lg font-semibold text-ink'>
          Statements
        </h2>
        <p className='text-sm text-ink/70'>
          Download a PDF with every transaction and your running balance.
          {coverageStart &&
            ` Statements go back to ${formatDate(coverageStart)}.`}
        </p>
      </div>
      <form
        onSubmit={submit}
        className='grid items-end gap-3 sm:flex sm:flex-wrap'
      >
        <div className='space-y-1'>
          <label
            htmlFor='statement-period'
            className='block text-sm font-medium text-ink'
          >
            Period
          </label>
          <select
            id='statement-period'
            value={choice}
            onChange={event => {
              setChoice(event.target.value);
              setJob(undefined);
              setFailure('');
            }}
            className='block w-full rounded-xl border border-line bg-surface px-3 py-2.5 text-ink focus:border-brass focus:outline-none focus:ring-2 focus:ring-brass'
          >
            {statementMonths(coverageStart ?? new Date()).map(month => (
              <option key={month.value} value={month.value}>
                {month.label}
              </option>
            ))}
            <option value={DATES}>Choose dates</option>
          </select>
        </div>
        {choice === DATES && (
          <>
            <Input
              type='date'
              label='First day'
              max={bankToday()}
              value={from}
              onChange={event => setFrom(event.target.value)}
            />
            <Input
              type='date'
              label='Last day'
              max={bankToday()}
              value={to}
              onChange={event => setTo(event.target.value)}
            />
          </>
        )}
        <Button type='submit' isLoading={waiting}>
          {waiting ? 'Preparing' : 'Get statement'}
        </Button>
      </form>
      {failure && <Alert>{failure}</Alert>}
      {status === 'READY' && (
        <div
          role='status'
          className='flex flex-wrap items-center gap-x-5 gap-y-2 rounded-2xl bg-[#f6f1e6] px-4 py-3 text-sm'
        >
          <span className='flex items-center gap-2 font-medium text-ink'>
            <FileText className='h-4 w-4 text-brass' aria-hidden='true' />
            Your statement is ready
          </span>
          <a
            className='font-semibold text-brass underline hover:text-ink'
            href={`${base}/document`}
          >
            Download PDF
          </a>
          <a
            className='text-ink/70 underline hover:text-ink'
            href={`${base}/download`}
          >
            Data file (JSON)
          </a>
        </div>
      )}
      {status === 'FAILED' && (
        <Alert>We couldn’t prepare that statement. Please try again.</Alert>
      )}
    </section>
  );
}
