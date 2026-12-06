'use client';

import { useEffect, useRef, useState } from 'react';
import { useAuth } from '@/lib/auth/context';
import { apiFetch } from '@/lib/api/fetch';
import { traceIdOf } from '@/lib/tracing';
import {
  Configuration,
  MovementsApi,
  ResponseError,
  type FetchAPI,
  type MovementIntent,
  type MovementOutcome,
} from '@/gen/openapi/transactions/src';

/**
 * One movement attempt. The idempotency key is minted once per attempt and saved with the
 * intent, so a reload or a retry after a network failure replays the same request instead of
 * moving the money twice.
 */
export type Submission = {
  key: string;
  intent: MovementIntent;
  outcome?: MovementOutcome;
  /** Trace id of the last request the server answered, for the Jaeger link. */
  traceId?: string;
};

// apiFetch renews an expired access token once and replays the request, like the rest of the app.
const fetchApi: FetchAPI = (input, init) =>
  apiFetch(typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, init);
const client = new MovementsApi(new Configuration({ basePath: '', fetchApi }));
export const MOVEMENT_RETRY_DELAY_MS = 2500;

export const SESSION_ENDED_MESSAGE =
  'Your session has ended. Sign in again to check this movement; the saved request will not be sent twice.';

export function useMovement(type: MovementIntent['type'], accountId: string) {
  const { user } = useAuth();
  const storageKey = user ? `banking.movement.${user.id}.${type}.${accountId}` : undefined;
  const [submission, setSubmission] = useState<Submission>();
  const [failure, setFailure] = useState('');
  const [loadedKey, setLoadedKey] = useState<string>();
  const [signedOut, setSignedOut] = useState(false);
  const draft = useRef<Submission | undefined>(undefined);
  const ready = Boolean(storageKey && storageKey === loadedKey);

  useEffect(() => {
    let cancelled = false;
    queueMicrotask(() => {
      if (cancelled) return;
      draft.current = undefined;
      setSubmission(undefined);
      setFailure('');
      setSignedOut(false);
      if (!storageKey) return;
      try {
        const saved = sessionStorage.getItem(storageKey);
        if (saved) {
          const next = JSON.parse(saved) as Submission;
          draft.current = next;
          setSubmission(next);
        }
        setLoadedKey(storageKey);
      } catch {
        setFailure('The browser could not recover the saved movement.');
      }
    });
    return () => {
      cancelled = true;
    };
  }, [storageKey]);

  useEffect(() => {
    if (
      !ready ||
      signedOut ||
      !storageKey ||
      !submission ||
      (submission.outcome && submission.outcome.status !== 'PENDING')
    )
      return;
    const controller = new AbortController();
    let timeout: ReturnType<typeof setTimeout>;
    async function check(current: Submission): Promise<void> {
      try {
        const options = { signal: controller.signal, cache: 'no-store' as const };
        const response = current.outcome
          ? await client.getMovementRaw({ id: current.outcome.id }, options)
          : await client.submitMovementRaw(
              { idempotencyKey: current.key, movementIntent: current.intent },
              options,
            );
        const outcome = await response.value();
        if (controller.signal.aborted) return;
        const next: Submission = {
          ...current,
          outcome,
          traceId: traceIdOf(response.raw) ?? current.traceId,
        };
        draft.current = next;
        sessionStorage.setItem(storageKey!, JSON.stringify(next));
        setFailure('');
        setSubmission(next);
      } catch (error) {
        if (controller.signal.aborted) return;
        const status = error instanceof ResponseError ? error.response.status : undefined;
        if (status === 401) {
          // apiFetch already tried to renew the session. Polling again cannot succeed, so stop
          // and keep the saved attempt: after signing in, the same key is checked again.
          setSignedOut(true);
          setFailure(SESSION_ENDED_MESSAGE);
          return;
        }
        if (!current.outcome && status !== undefined && [400, 404, 422].includes(status)) {
          sessionStorage.removeItem(storageKey!);
          draft.current = undefined;
          setSubmission(undefined);
          setFailure('The movement could not be accepted. Check the amount, currency, and accounts.');
          return;
        }
        if (status === 409) {
          setFailure(
            'The saved key conflicts with a previous movement. Contact support before submitting again.',
          );
          return;
        }
        setFailure('The movement status is temporarily unavailable. Retrying the saved request.');
        timeout = setTimeout(() => void check(current), MOVEMENT_RETRY_DELAY_MS);
      }
    }
    timeout = setTimeout(
      () => void check(submission),
      submission.outcome ? MOVEMENT_RETRY_DELAY_MS : 0,
    );
    return () => {
      clearTimeout(timeout);
      controller.abort();
    };
  }, [ready, signedOut, storageKey, submission]);

  function submit(intent: MovementIntent) {
    if (!ready || !storageKey || draft.current) return;
    const next = { intent, key: crypto.randomUUID() };
    try {
      sessionStorage.setItem(storageKey, JSON.stringify(next));
      draft.current = next;
      setSubmission(next);
      setFailure('');
    } catch {
      setFailure('This browser could not save the request. The movement was not submitted.');
    }
  }

  function startNew() {
    if (
      !ready ||
      !storageKey ||
      !draft.current?.outcome ||
      draft.current.outcome.status === 'PENDING'
    )
      return;
    sessionStorage.removeItem(storageKey);
    draft.current = undefined;
    setSubmission(undefined);
    setFailure('');
  }

  return {
    submit,
    startNew,
    submission: ready ? submission : undefined,
    failure,
    ready,
    signedOut,
  };
}
