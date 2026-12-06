# Authentication and edge security

Current behaviour of identity, tokens and the edge. The original design is in
[`specs/authentication-and-user-management`](specs/authentication-and-user-management/design.md).

## Tokens

`user-service` issues two tokens at `POST /api/v1/users/login`:

| Token | Form | Lifetime | Where it lives |
|---|---|---|---|
| Access token | JWT, HS256, claims `sub`, `userId`, `roles`, `jti`, `iss`, `aud`, header `kid` | 15 min (`ACCESS_TOKEN_TTL_MINUTES`) | HttpOnly `auth_token` cookie (session cookie, `SameSite=Lax`, path `/`) |
| Refresh token | 32 random bytes, base64url, opaque | 7 days (`REFRESH_TOKEN_TTL_DAYS`) | HttpOnly `refresh_token` cookie, `SameSite=Strict`, `Secure` behind HTTPS, path `/api/v1/users/refresh` |

The login response body also carries `refreshToken`, `expiresIn` and `refreshExpiresIn`. This is a
behaviour change for non-cookie clients (scripts, the simulation client, other services): they now
receive a refresh token they must store and rotate, and their access token expires after 15 minutes
instead of living for a day. The Next.js login route strips all three token fields and sets the
cookies instead when the request has `X-Banking-Session: cookie`.

**Issuer and audience.** Access tokens carry `iss` = `JWT_ISSUER` (default `banking-user-service`)
and `aud` = `JWT_AUDIENCE` (default `banking-api`). `user-service` and the gateway reject tokens
without both; set the same values on the two. The other services ignore `iss`/`aud` on customer
tokens today (PyJWT-based verifiers must pass the audience or turn off its audience check, because
PyJWT rejects any token that has an `aud` it was not told to expect). The gateway also rejects a
valid token without a `userId` claim.

**Login timing.** When the username or email is unknown, `user-service` still runs one bcrypt
verification against a dummy hash, so response time does not reveal whether an account exists.

**Async work (ai-worker).** Workflows that call banking tools carry the caller's access token. It
expires 15 minutes after login or its last refresh, so a workflow that runs longer, or is retried
after that, gets 401 from the gateway. Nothing refreshes tokens on its behalf; such work needs a
service credential or a token-exchange step, which is not built.

### Refresh and rotation

`POST /api/v1/users/refresh` with `{"refreshToken": "..."}` returns a new access token and a new
refresh token. Every refresh token is single use.

* Only the SHA-256 of a refresh token is stored (`user_service.refresh_tokens`).
* Each login starts a **family** (`family_id`). A refresh marks the presented token used and
  inserts its successor in the same family. The claim is one conditional `UPDATE ... WHERE used_at
  IS NULL`, so two concurrent requests with the same token cannot both succeed.
* **Reuse grace.** Presenting a token that was exchanged at most `REFRESH_REUSE_GRACE_SECONDS`
  ago (default 10) is treated as a duplicate request (two tabs, a retry after a lost response),
  not theft. Only hashes are stored, so the first successor cannot be returned again; the
  duplicate is given a *sibling* token in the same family, and the first successor's id is kept in
  `replaced_by_id`. Both successors stay valid.
* **Reuse detection:** presenting a used token after the grace period revokes its whole family.
  Both the thief and the legitimate client are signed out; the next login starts a new family.
  Trade-off: a thief who replays within the grace period gets a working sibling, so the window
  (and the damage) is bounded by that value; lower it to tighten, at the cost of more sign-outs
  from slow clients.
* An unexpected error in `POST /api/v1/users/refresh` is `503` with `Retry-After`, never `400`, so
  clients keep their session and retry; `401` means the token is dead.
* `POST /api/v1/users/logout` with the refresh token revokes its family. It is idempotent and
  answers 204 for unknown tokens.
* **Absolute session cap.** A family records `family_created_at`, and no token in it expires after
  that plus `REFRESH_MAX_SESSION_DAYS` (default 30), however active the user is. Within the cap,
  each rotation issues a full TTL (sliding).
* A background service prunes refresh tokens that expired more than a day ago and login-failure
  rows older than a day, hourly (`TokenCleanupService`).

The table is created by `database/init/02-user-service-schema.sql`, the migration
`database/migrations/user-service/V3__Create_refresh_tokens.sql`, and idempotently by
`user-service` at startup.

### Browser flow (Next.js)

The refresh cookie is only sent to `/api/v1/users/refresh`, so ordinary API calls never carry it.
When an API call returns 401, `lib/auth/refresh-client.ts` calls that route once (all concurrent
401s share the one request), the route proxies to the gateway, rotates the cookies and the call is
replayed. Only a `401` from the route (the refresh token is dead) ends the session: both cookies
are cleared and the app goes to `/login`. If the refresh was merely unavailable (offline, `429`,
`5xx`) the original `401` is returned to the caller, the cookies stay and the user is not
redirected. The route clears cookies only when the gateway answered `401`.

Every browser call that goes to `/api/...` uses this path: the axios client through an interceptor,
and plain `fetch` callers through `apiFetch` (`lib/api/fetch.ts`), which does the same
refresh-and-replay and redirects only on a rejected refresh token.

The route is also single-flight on the server (`lib/auth/refresh-server.ts`): requests carrying the
same refresh token while an exchange is running share it. Nothing is cached once it finishes. A
duplicate or late request, including one that lands on another Next.js replica, is handled by the
server-side reuse grace above, so no session affinity is needed.

Logout calls `DELETE /api/v1/users/refresh` (revokes upstream, clears both cookies) and then
`POST /api/v1/users/logout` (clears the access cookie).

## Signing-key rotation

Access tokens carry `kid` = `"k" + first 8 hex chars of HMAC-SHA256(key = secret, message =
"jwt-kid")`. `user-service` and the gateway compute the same value for each secret they hold (pinned
as `k0bbe6423` for the secret `secret` in both test suites), so no kid configuration is needed. Set
`JWT_KID` / `JWT_KID_PREVIOUS` on both to use your own labels instead.

| Variable | Meaning |
|---|---|
| `JWT_SECRET` | Current key. Required, with no default: `user-service` and the gateway refuse to start without it. `user-service` signs with it; everyone verifies with it. |
| `JWT_SECRET_PREVIOUS` | Optional, verify-only. Supported by `user-service` and `api-gateway`. |
| `JWT_KID`, `JWT_KID_PREVIOUS` | Optional explicit key ids, overriding the derived ones. Same value on `user-service` and `api-gateway`. |
| `JWT_ISSUER`, `JWT_AUDIENCE` | `iss` / `aud` stamped by `user-service` and required by `user-service` and `api-gateway`. Defaults `banking-user-service` / `banking-api`; same values on both. |
| `JWT_REQUIRE_NON_DEFAULT_SECRET` | `true` refuses to start with a published demo secret. Off by default, because the Compose and Kubernetes base manifests still ship one. |

Startup checks (`user-service` and `api-gateway`): a missing secret, or one shorter than 32 bytes, stops the service.
A published demo secret (the one in `docker-compose.yml` and the Kubernetes manifests) only logs a
warning unless `JWT_REQUIRE_NON_DEFAULT_SECRET=true`, so the default local stack still starts. Set
it, and private secrets, in any real deployment.

The gateway accepts a token whose `kid` matches either secret, tries both for tokens without a
`kid` (issued before this change), and rejects an unknown `kid`.

**Other services (accounts, transactions, disputes, kyc, cards, knowledge, ai, ...) still verify
with `JWT_SECRET` only.** Until they are made `kid`-aware, rotate like this:

1. Set the new value as `JWT_SECRET` and the old one as `JWT_SECRET_PREVIOUS` on `user-service` and
   `api-gateway`; set the new `JWT_SECRET` on every other service. Roll all of them together.
2. Tokens signed with the old key still pass the gateway, but a downstream service rejects them
   with 401. Browsers recover on their own (the 401 triggers a refresh, which mints a token with the
   new key). Other clients log in again. Access tokens are 15 minutes, so this settles quickly.
3. After one access-token lifetime, remove `JWT_SECRET_PREVIOUS`.

Follow-up: give each service a `kid`-aware verifier with a current and a previous key (a small
change in each JWT utility), after which step 2 disappears and rotation is zero-downtime.

Follow-up: move access tokens from HS256 to an asymmetric algorithm (RS256 or EdDSA) with a JWKS
endpoint on `user-service`. Today every verifier holds `JWT_SECRET`, so any service that can verify
tokens can also mint them. With a key pair only `user-service` signs, and the rotation steps above
become publishing a new key in the JWKS.

## Edge protections (api-gateway)

**Identity headers.** The gateway strips client-sent `X-User-Id`, `X-User-Roles` and
`X-Username` from every request, public and health routes included (`IdentityHeaderStripFilter`),
and sets `X-User-Id` itself only from a validated token. Downstream services still verify the JWT.

**Rate limiting.** Spring Cloud Gateway `RequestRateLimiter` backed by Redis (token bucket per key).
Rejections are `429` `application/problem+json` with `code: RATE_LIMITED` and `Retry-After`. If
Redis is unreachable the limiter fails open; Redis calls time out after 250 ms
(`REDIS_COMMAND_TIMEOUT`, `REDIS_CONNECT_TIMEOUT`) so a hung Redis costs little per request.

| Routes | Key | Default (tokens/s, burst) | Env |
|---|---|---|---|
| authenticated routes | `user:<userId>` from the validated JWT | 10, 20 | `GATEWAY_RATE_LIMIT_USER_RATE`, `_BURST` |
| login, register | `auth:<client IP>` | 2, 20 | `GATEWAY_RATE_LIMIT_AUTH_RATE`, `_BURST` |
| refresh, logout | `refresh:<client IP>` | 5, 60 | `GATEWAY_RATE_LIMIT_REFRESH_RATE`, `_BURST` |
| check-username, check-email | `lookup:<client IP>` | 5, 30 | `GATEWAY_RATE_LIMIT_LOOKUP_RATE`, `_BURST` |

Refresh has its own, larger bucket because a signed-in session refreshes every access-token lifetime
per tab, and users behind one NAT should not spend each other's login budget.

`GATEWAY_RATE_LIMITER_ENABLED=false` turns limiting off (the replay gate does this). Load
generators that log in from one address, such as the simulation client, may need higher auth
limits.

**Client IP and spoofing.** The gateway takes the client IP from the right-most `X-Forwarded-For`
entry (`GATEWAY_TRUSTED_PROXIES=1`), the one the nearest proxy appended. For browser traffic that
proxy is Next.js, which never forwards the browser's own `X-Forwarded-For`. It works out the client
itself and sends the gateway exactly one entry: with `TRUSTED_INGRESS_HOPS=N` (default 0) the entry
N places from the right of the incoming header, the one the Nth trusted ingress appended, and only
if it is a valid IP. With the default 0 the header is ignored, the gateway sees Next.js's own
address and all browsers share one bucket (coarse but not spoofable). Set `TRUSTED_INGRESS_HOPS` to
the real number of proxies in front of Next.js, never higher. Anything that can reach the gateway
directly can choose its own IP, so the gateway must not be published to the internet: Compose binds
it to `127.0.0.1:8080`, and in Kubernetes only Next.js (and other in-cluster callers) should reach
the Service. Set `GATEWAY_TRUSTED_PROXIES=0` to use the socket peer instead.

**Per-account login throttle.** Because per-IP limits can be sidestepped by a client that can vary
its address, `user-service` also counts failed logins per submitted username or email (case
insensitive, whether or not the account exists) in `user_service.login_failures`: after
`LOGIN_FAILURE_LIMIT` (10) failures within `LOGIN_FAILURE_WINDOW_MINUTES` (15) further logins for it
get `429` with `Retry-After` until the oldest failure ages out, and a successful login clears the
count. State is in Postgres, so it holds across replicas. Trade-off: anyone can lock a known
username out for up to the window; the gateway's per-IP limit bounds how fast one source can do it.

**CORS.** Explicit origins from `CORS_ALLOWED_ORIGINS` (comma separated, default
`http://localhost:3000`), explicit methods and request headers, credentials allowed. The gateway
refuses to start if a wildcard origin is combined with credentials (`CorsHardeningValidator`).

**Security headers** on every response, including errors and 429s: `X-Content-Type-Options: nosniff`,
`X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, a deny-all `Content-Security-Policy`,
`Permissions-Policy`, `Cache-Control: no-store` when the service set none, and
`Strict-Transport-Security` when the request is HTTPS (directly or `X-Forwarded-Proto: https`).

**Request size.** Bodies over 1 MiB (`GATEWAY_MAX_BODY_BYTES`) get `413` problem+json; document
uploads under `/api/v1/knowledge/` may be 25 MiB (`GATEWAY_MAX_UPLOAD_BYTES`). A declared
`Content-Length` is checked up front, and a chunked body is counted as it streams.
`user-service` caps bodies at 16 KiB.

## Frontend headers

`next.config.ts` sets `Content-Security-Policy`, `X-Content-Type-Options`, `X-Frame-Options`,
`Referrer-Policy` and `Permissions-Policy` on every response (`src/lib/security/headers.ts`);
`src/proxy.ts` adds `Strict-Transport-Security` over HTTPS. The CSP allows `'unsafe-inline'`
scripts because Next.js emits inline bootstrap scripts; moving to per-request nonces would remove
that. `'unsafe-eval'` is allowed only outside production builds.

## Identity verification providers

After a registration `user-service` can run advisory checks (Socure email risk, Jumio initiation,
HIBP breach lookup). They are **off by default**: a provider runs only when its base URL is set
(`SOCURE_BASE_URL`, `JUMIO_BASE_URL`, `HIBP_BASE_URL`), with its key (`SOCURE_API_KEY`,
`JUMIO_API_TOKEN`, `HIBP_API_KEY`) if one is set. There are no built-in provider hosts or
placeholder keys. The provider-isolation overlay, the Temporal test stack and the replay gate point
the URLs at fixtures. The checks run after the response; each outcome is logged as a status code,
failures are logged and never affect registration, emails are logged masked (`a***@example.com`)
and URL-encoded in the HIBP path. Results are not stored or acted on.

## Simulation users

`user-service` seeds the load client's named customer pool at startup only with
`SEED_SIM_USERS=true`. `SIM_USER_PASSWORD` is then required (there is no built-in password) and
`SIM_USER_COUNT` sets the pool size (default 1000). Existing usernames are left alone.

## Registration input rules

Enforced by `user-service` (`RegistrationValidator`) and mirrored by the frontend schema:

* username 3-50 characters, letters, digits, `.`, `_`, `-`, starting with a letter or digit
  (the UI form is stricter: letters, digits, `_`)
* email in `local@domain.tld` form, at most 100 characters
* password 8-72 bytes (bcrypt reads 72), with a lowercase letter, an uppercase letter and a digit

Failures are `400` with every problem in `message`, joined by `; `.

## Contracts and generated code

`contracts/openapi/users.yaml` is the source of truth. The Go clients for the Temporal journey tests
(`tests/integration/temporal/openapi/users`) are regenerated with `make generate-openapi-temporal`.
The C# models under `backend/user-service/Generated/` have no generator in this repository, are
kept in line with `users.yaml` by hand, and are **not** diffed by CI, so check them when the
contract changes.
