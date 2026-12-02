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

// Concurrent requests carrying the same refresh token (several tabs, or a page and its prefetch)
// share one upstream exchange while it is running, which avoids needless rotations. This is
// only an optimisation within one Next.js process. The guarantee that a duplicate or late
// request does not look like theft lives in user-service: a token presented again within its
// reuse grace period (REFRESH_REUSE_GRACE_SECONDS) is answered with a sibling token in the same
// family. Nothing is cached after the exchange settles, so no token outlives its response here.
const inFlight = new Map<string, Promise<RefreshOutcome>>();

export function refreshSingleFlight(
  refreshToken: string,
  exchange: (refreshToken: string) => Promise<RefreshOutcome>,
): Promise<RefreshOutcome> {
  const existing = inFlight.get(refreshToken);
  if (existing) return existing;

  const promise = exchange(refreshToken);
  inFlight.set(refreshToken, promise);
  const forget = () => inFlight.delete(refreshToken);
  promise.then(forget, forget);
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
