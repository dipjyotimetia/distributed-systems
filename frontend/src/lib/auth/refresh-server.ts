export type RefreshOutcome =
  | {
      kind: 'ok';
      profile: Record<string, unknown>;
      accessToken: string;
      refreshToken: string;
      refreshExpiresIn?: number;
    }
  /** The refresh token is unknown, expired, revoked or was replayed: the session is over. */
  | { kind: 'rejected' }
  /** The gateway or user-service could not answer; the session may still be good. */
  | { kind: 'unavailable'; status: number; retryAfter?: string };

// Refresh tokens are single use, so two concurrent exchanges of the same token would look
// like a replay and revoke the whole session. Callers that present the same token while an
// exchange is running share its result. A successful result is kept for a few seconds more,
// for a request that was already on its way with the old cookie when the new one was set.
const inFlight = new Map<string, Promise<RefreshOutcome>>();
const GRACE_MS = 10_000;

export function refreshSingleFlight(
  refreshToken: string,
  exchange: (refreshToken: string) => Promise<RefreshOutcome>,
): Promise<RefreshOutcome> {
  const existing = inFlight.get(refreshToken);
  if (existing) return existing;

  const promise = exchange(refreshToken);
  inFlight.set(refreshToken, promise);
  const forget = () => inFlight.delete(refreshToken);
  promise.then(
    (outcome) => {
      if (outcome.kind === 'ok') {
        const timer = setTimeout(forget, GRACE_MS);
        // Do not keep the process (or a Jest run) alive for the grace period.
        if (typeof timer === 'object' && 'unref' in timer) timer.unref();
      } else {
        forget();
      }
    },
    forget,
  );
  return promise;
}

/** Test hook: drops any remembered exchanges. */
export function resetRefreshSingleFlight() {
  inFlight.clear();
}

const TOKEN_FIELDS = ['token', 'refreshToken', 'expiresIn', 'refreshExpiresIn'];

/** Splits the user-service login/refresh body into tokens and the profile the browser may see. */
export function splitSessionBody(
  data: Record<string, unknown>,
): Extract<RefreshOutcome, { kind: 'ok' }> | null {
  const { token, refreshToken, refreshExpiresIn } = data;
  if (typeof token !== 'string' || !token) return null;
  if (typeof refreshToken !== 'string' || !refreshToken) return null;
  const profile = Object.fromEntries(
    Object.entries(data).filter(([key]) => !TOKEN_FIELDS.includes(key)),
  );
  return {
    kind: 'ok',
    profile,
    accessToken: token,
    refreshToken,
    refreshExpiresIn:
      typeof refreshExpiresIn === 'number' ? refreshExpiresIn : undefined,
  };
}
