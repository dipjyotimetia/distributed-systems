'use client';

import Link from 'next/link';
import { useEffect, useState } from 'react';
import StatusPill from '@/components/ui/StatusPill';
import {
  agentApi,
  type IncidentBrief,
  type OpsIncident,
} from '@/lib/api/agent';

function safeLink(link: string | undefined) {
  if (!link) return undefined;
  try {
    const url = new URL(link);
    return url.protocol === 'http:' || url.protocol === 'https:'
      ? url.toString()
      : undefined;
  } catch {
    return undefined;
  }
}

export function IncidentList() {
  const [incidents, setIncidents] = useState<OpsIncident[]>();
  const [error, setError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    agentApi
      .incidents(controller.signal)
      .then(setIncidents)
      .catch((failure: unknown) => {
        if (!controller.signal.aborted) {
          setError(
            failure instanceof Error
              ? failure.message
              : 'Incidents unavailable.',
          );
        }
      });
    return () => controller.abort();
  }, []);

  return (
    <div className='mx-auto max-w-3xl space-y-3'>
      {error && (
        <p role='alert' className='text-red-700'>
          {error}
        </p>
      )}
      {!error && !incidents && (
        <p role='status' className='text-sm text-ink/70'>
          Loading incidents…
        </p>
      )}
      {incidents?.length === 0 && (
        <p className='text-sm text-ink/70'>No incidents yet.</p>
      )}
      <ul className='space-y-2'>
        {incidents?.map(incident => (
          <li
            key={incident.incidentId}
            className='flex flex-wrap items-center justify-between gap-2 rounded-2xl border border-line bg-surface p-4'
          >
            <div>
              <Link
                className='font-medium text-ink underline'
                href={`/operations/incidents/${encodeURIComponent(incident.incidentId)}`}
              >
                {incident.alertName ?? incident.incidentId}
              </Link>
              <p className='text-sm text-ink/70'>
                {[incident.service, incident.severity]
                  .filter(Boolean)
                  .join(' · ')}
                {incident.startedAt &&
                  ` · ${new Date(incident.startedAt).toLocaleString()}`}
              </p>
              {incident.brief && (
                <p className='mt-1 text-sm text-ink'>
                  {incident.brief.summary}
                </p>
              )}
            </div>
            <StatusPill status={incident.status} />
          </li>
        ))}
      </ul>
    </div>
  );
}

export function BriefView({ brief }: { brief: IncidentBrief }) {
  return (
    <div className='space-y-5'>
      <section aria-labelledby='brief-summary'>
        <h2 id='brief-summary' className='text-lg font-semibold text-ink'>
          Summary
        </h2>
        <p className='mt-1 whitespace-pre-wrap text-ink'>{brief.summary}</p>
      </section>
      <section aria-labelledby='brief-cause'>
        <h2 id='brief-cause' className='text-lg font-semibold text-ink'>
          Likely cause
        </h2>
        <p className='mt-1 whitespace-pre-wrap text-ink'>{brief.likelyCause}</p>
      </section>
      <section aria-labelledby='brief-evidence'>
        <h2 id='brief-evidence' className='text-lg font-semibold text-ink'>
          Evidence
        </h2>
        {brief.evidence.length === 0 && (
          <p className='mt-1 text-sm text-ink/70'>No evidence was collected.</p>
        )}
        <ul className='mt-2 space-y-2'>
          {brief.evidence.map((item, index) => {
            const href = safeLink(item.link);
            return (
              <li
                key={`${item.source}-${index}`}
                className='rounded-2xl border border-line bg-surface p-3 text-sm'
              >
                <p className='font-medium text-ink'>
                  <span className='mr-2 rounded-full bg-stone-100 px-2 py-0.5 text-xs uppercase'>
                    {item.source}
                  </span>
                  {item.title}
                </p>
                <p className='mt-1 whitespace-pre-wrap text-ink/80'>
                  {item.detail}
                </p>
                {href && (
                  <a
                    href={href}
                    target='_blank'
                    rel='noopener noreferrer'
                    className='mt-1 inline-block underline'
                  >
                    Open in {item.source}
                  </a>
                )}
              </li>
            );
          })}
        </ul>
      </section>
      <section aria-labelledby='brief-runbook'>
        <h2 id='brief-runbook' className='text-lg font-semibold text-ink'>
          Suggested runbook
        </h2>
        <p className='text-xs font-medium uppercase tracking-wide text-ink/70'>
          Suggestions only — nothing has been run
        </p>
        <ul className='mt-2 space-y-1'>
          {brief.suggestedRunbook.map((step, index) => (
            <li key={index}>
              <label className='flex items-start gap-2 text-sm text-ink'>
                <input type='checkbox' className='mt-1' />
                <span>{step}</span>
              </label>
            </li>
          ))}
        </ul>
      </section>
      <p className='text-xs text-ink/60'>
        Generated {new Date(brief.generatedAt).toLocaleString()}
      </p>
    </div>
  );
}

export function IncidentDetail({ incidentId }: { incidentId: string }) {
  const [incident, setIncident] = useState<OpsIncident>();
  const [error, setError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    agentApi
      .incident(incidentId, controller.signal)
      .then(setIncident)
      .catch((failure: unknown) => {
        if (!controller.signal.aborted) {
          setError(
            failure instanceof Error
              ? failure.message
              : 'Incident unavailable.',
          );
        }
      });
    return () => controller.abort();
  }, [incidentId]);

  return (
    <div className='mx-auto max-w-3xl space-y-4'>
      <Link href='/operations/incidents' className='text-sm underline'>
        All incidents
      </Link>
      {error && (
        <p role='alert' className='text-red-700'>
          {error}
        </p>
      )}
      {!error && !incident && (
        <p role='status' className='text-sm text-ink/70'>
          Loading incident…
        </p>
      )}
      {incident && (
        <>
          <div className='flex flex-wrap items-center gap-3'>
            <h1 className='text-2xl font-semibold text-ink'>
              {incident.alertName ?? incident.incidentId}
            </h1>
            <StatusPill status={incident.status} />
          </div>
          <p className='text-sm text-ink/70'>
            {[incident.service, incident.severity].filter(Boolean).join(' · ')}
          </p>
          {incident.brief ? (
            <BriefView brief={incident.brief} />
          ) : (
            <p role='status' className='text-sm text-ink/70'>
              {incident.status === 'RUNNING'
                ? 'The brief is still being prepared.'
                : 'No brief is available for this incident.'}
            </p>
          )}
        </>
      )}
    </div>
  );
}
