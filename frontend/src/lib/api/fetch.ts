import { redirectToLogin, refreshSession, skipsRefresh } from '../auth/refresh-client';

/**
 * `fetch` for the browser's own API calls (relative `/api/...` URLs) that keeps a signed-in
 * session alive. The access token cookie is short lived, so a 401 usually means "expired", not
 * "signed out". On a 401 this renews the session once through the shared single-flight refresh
 * and replays the request, exactly like the axios client's interceptor.
 *
 * - refresh renewed: the replayed response is returned.
 * - refresh rejected by the server (the session is over): the browser goes to /login and the
 *   original 401 is returned.
 * - refresh unavailable (offline, 429, 5xx): the original 401 is returned and the user stays
 *   put, since the session may still be good.
 *
 * The request init is reused for the replay, so bodies must be replayable (strings, FormData,
 * URLSearchParams), not streams. Use plain `fetch` for server-side code.
 */
export async function apiFetch(input: string, init?: RequestInit): Promise<Response> {
  const send = () => (init === undefined ? fetch(input) : fetch(input, init));
  const response = await send();
  if (response.status !== 401 || skipsRefresh(input)) {
    return response;
  }
  const result = await refreshSession();
  if (result === 'renewed') {
    return send();
  }
  if (result === 'rejected') {
    redirectToLogin();
  }
  return response;
}
