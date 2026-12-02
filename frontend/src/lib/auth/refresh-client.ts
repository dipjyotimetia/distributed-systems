import type { AxiosError, AxiosInstance, InternalAxiosRequestConfig } from 'axios';

export const REFRESH_PATH = '/api/v1/users/refresh';

// Paths whose 401 means "wrong credentials" or "no session", never "expired access token".
const NO_REFRESH_PATHS = [
  REFRESH_PATH,
  '/api/v1/users/login',
  '/api/v1/users/register',
  '/api/v1/users/logout',
];

let inFlight: Promise<boolean> | null = null;

/**
 * Asks the server to renew the session from the refresh cookie. Calls made while a refresh
 * is already running share it, because a refresh token can be used only once. Resolves true
 * when new cookies were set and false when the session is over or could not be renewed.
 */
export function refreshSession(): Promise<boolean> {
  if (!inFlight) {
    inFlight = fetch(REFRESH_PATH, {
      method: 'POST',
      credentials: 'same-origin',
      cache: 'no-store',
    })
      .then((response) => response.ok)
      .catch(() => false)
      .finally(() => {
        inFlight = null;
      });
  }
  return inFlight;
}

function pathOf(config: InternalAxiosRequestConfig): string {
  const url = config.url ?? '';
  return url.split('?')[0];
}

type RetriableConfig = InternalAxiosRequestConfig & { _refreshed?: boolean };

/**
 * On a 401 from an API call, renews the session once and replays the request. When the
 * refresh fails, `onSessionLost` runs and the original 401 is returned to the caller.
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
        NO_REFRESH_PATHS.includes(pathOf(config))
      ) {
        return Promise.reject(error);
      }
      config._refreshed = true;
      if (await refreshSession()) {
        return instance.request(config);
      }
      onSessionLost?.();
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
