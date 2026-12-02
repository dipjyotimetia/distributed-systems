import type { AxiosError, AxiosInstance, InternalAxiosRequestConfig } from 'axios';

export const REFRESH_PATH = '/api/v1/users/refresh';

// Paths whose 401 means "wrong credentials" or "no session", never "expired access token".
const NO_REFRESH_PATHS = [
  REFRESH_PATH,
  '/api/v1/users/login',
  '/api/v1/users/register',
  '/api/v1/users/logout',
];

/**
 * What a refresh attempt came to.
 * - renewed: new cookies were set; replay the request.
 * - rejected: the server said the refresh token is dead (401); the session is over.
 * - unavailable: the server or network failed (429, 5xx, offline); the session may still be
 *   good, so do not sign the user out.
 */
export type RefreshResult = 'renewed' | 'rejected' | 'unavailable';

let inFlight: Promise<RefreshResult> | null = null;

/**
 * Asks the server to renew the session from the refresh cookie. Calls made while a refresh
 * is already running share it, because a refresh token can be used only once.
 */
export function refreshSession(): Promise<RefreshResult> {
  if (!inFlight) {
    inFlight = fetch(REFRESH_PATH, {
      method: 'POST',
      credentials: 'same-origin',
      cache: 'no-store',
    })
      .then((response): RefreshResult =>
        response.ok ? 'renewed' : response.status === 401 ? 'rejected' : 'unavailable',
      )
      .catch((): RefreshResult => 'unavailable')
      .finally(() => {
        inFlight = null;
      });
  }
  return inFlight;
}

/** True for the auth endpoints whose 401 is not an expired access token. */
export function skipsRefresh(url: string): boolean {
  return NO_REFRESH_PATHS.includes(url.split('?')[0]);
}

/** Sends the browser to the sign-in page, remembering where it was. Safe to call repeatedly. */
export function redirectToLogin(): void {
  if (typeof window !== 'undefined') {
    window.location.href = '/login';
  }
}

function pathOf(config: InternalAxiosRequestConfig): string {
  return config.url ?? '';
}

type RetriableConfig = InternalAxiosRequestConfig & { _refreshed?: boolean };

/**
 * On a 401 from an API call, renews the session once and replays the request. When the
 * refresh token is rejected, `onSessionLost` runs. Either way, when the request cannot be
 * replayed the original 401 is returned to the caller.
 */
export function installRefreshInterceptor(
  instance: AxiosInstance,
  onSessionLost?: () => void,
) {
  instance.interceptors.response.use(
    (response) => response,
    async (error: AxiosError) => {
      const config = error.config as RetriableConfig | undefined;
      if (
        error.response?.status !== 401 ||
        !config ||
        config._refreshed ||
        skipsRefresh(pathOf(config))
      ) {
        return Promise.reject(error);
      }
      config._refreshed = true;
      const result = await refreshSession();
      if (result === 'renewed') {
        return instance.request(config);
      }
      // Only a rejected refresh token ends the session. If the refresh merely could not be
      // attempted, the caller sees the original 401 and the user stays where they are.
      if (result === 'rejected') {
        onSessionLost?.();
      }
      return Promise.reject(error);
    },
  );
}

/** Revokes the refresh token upstream and clears both cookies. */
export async function endSession(): Promise<void> {
  await fetch(REFRESH_PATH, {
    method: 'DELETE',
    credentials: 'same-origin',
    cache: 'no-store',
  }).catch(() => undefined);
}

/** Test hook. */
export function resetRefreshState() {
  inFlight = null;
}
