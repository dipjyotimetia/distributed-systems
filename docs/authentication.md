# Authentication and edge security

Current behaviour of identity, tokens and the edge. The original design is in
[`specs/authentication-and-user-management`](specs/authentication-and-user-management/design.md).

## Tokens

`user-service` issues two tokens at `POST /api/v1/users/login`:

| Token | Form | Lifetime | Where it lives |
|---|---|---|---|
| Access token | JWT, HS256, claims `sub`, `userId`, `roles`, `jti`, header `kid` | 15 min (`ACCESS_TOKEN_TTL_MINUTES`) | HttpOnly `auth_token` cookie (session cookie, `SameSite=Lax`, path `/`) |
| Refresh token | 32 random bytes, base64url, opaque | 7 days (`REFRESH_TOKEN_TTL_DAYS`) | HttpOnly `refresh_token` cookie, `SameSite=Strict`, `Secure` behind HTTPS, path `/api/v1/users/refresh` |

The login response body also carries `refreshToken`, `expiresIn` and `refreshExpiresIn` for
non-browser clients. The Next.js login route strips all three token fields and sets the cookies
instead when the request has `X-Banking-Session: cookie`.

### Refresh and rotation

`POST /api/v1/users/refresh` with `{"refreshToken": "..."}` returns a new access token and a new
refresh token. Every refresh token is single use.

* Only the SHA-256 of a refresh token is stored (`user_service.refresh_tokens`).
* Each login starts a **family** (`family_id`). A refresh marks the presented token used and
  inserts its successor in the same family. The claim is one conditional `UPDATE ... WHERE used_at
  IS NULL`, so two concurrent requests with the same token cannot both succeed.
* **Reuse detection:** presenting a token that was already used revokes its whole family. Both the
  thief and the legitimate client are signed out; the next login starts a new family.
* `POST /api/v1/users/logout` with the refresh token revokes its family. It is idempotent and
  answers 204 for unknown tokens.
* Refresh lifetime is sliding: each rotation issues a full TTL. There is no absolute family
  lifetime yet. Expired rows older than a day are deleted when that user next logs in.

The table is created by `database/init/02-user-service-schema.sql`, the migration
`database/migrations/user-service/V3__Create_refresh_tokens.sql`, and idempotently by
`user-service` at startup.

### Browser flow (Next.js)

The refresh cookie is only sent to `/api/v1/users/refresh`, so ordinary API calls never carry it.
When an API call returns 401, `lib/auth/refresh-client.ts` calls that route once (all concurrent
401s share the one request), the route proxies to the gateway, rotates the cookies and the call is
replayed. If the refresh fails, both cookies are cleared and the app goes to `/login`.

The route is also single-flight on the server (`lib/auth/refresh-server.ts`): requests carrying the
same refresh token share one upstream exchange, and the result is kept for 10 seconds for a request
that left the browser before the new cookie arrived. This is in-process, so with several Next.js
replicas a duplicate that lands on another replica looks like a replay. Use session affinity for
`/api/v1/users/refresh`, or accept a sign-out in that rare race.

Logout calls `DELETE /api/v1/users/refresh` (revokes upstream, clears both cookies) and then
`POST /api/v1/users/logout` (clears the access cookie).

## Signing-key rotation

Access tokens carry `kid` = `"k" + first 8 hex chars of SHA-256(secret)`. The gateway computes the
same value for each secret it holds, so no kid configuration is needed.

| Variable | Meaning |
|---|---|
| `JWT_SECRET` | Current key. `user-service` signs with it; everyone verifies with it. |
| `JWT_SECRET_PREVIOUS` | Optional, verify-only. Supported by `user-service` and `api-gateway`. |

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

## Edge protections (api-gateway)

**Rate limiting.** Spring Cloud Gateway `RequestRateLimiter` backed by Redis (token bucket per key).
Rejections are `429` `application/problem+json` with `code: RATE_LIMITED` and `Retry-After`. If
Redis is unreachable the limiter fails open.

| Routes | Key | Default (tokens/s, burst) | Env |
|---|---|---|---|
| authenticated routes | `user:<userId>` from the validated JWT | 10, 20 | `GATEWAY_RATE_LIMIT_USER_RATE`, `_BURST` |
| login, register, refresh, logout | `auth:<client IP>` | 2, 20 | `GATEWAY_RATE_LIMIT_AUTH_RATE`, `_BURST` |
| check-username, check-email | `lookup:<client IP>` | 5, 30 | `GATEWAY_RATE_LIMIT_LOOKUP_RATE`, `_BURST` |

`GATEWAY_RATE_LIMITER_ENABLED=false` turns limiting off (the replay gate does this). Load
generators that log in from one address, such as the simulation client, may need higher auth
limits.

The client IP is the right-most `X-Forwarded-For` entry (`GATEWAY_TRUSTED_PROXIES=1`), which is the
one the nearest proxy appended. The Next.js proxy routes pass the header from the ingress along.
Without an ingress in front of Next.js (plain Compose) every browser looks like one IP. Do not expose
the gateway directly to the internet with `GATEWAY_TRUSTED_PROXIES` above 0; set it to 0 to use the
socket peer.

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

## Registration input rules

Enforced by `user-service` (`RegistrationValidator`) and mirrored by the frontend schema:

* username 3-50 characters, letters, digits, `.`, `_`, `-`, starting with a letter or digit
  (the UI form is stricter: letters, digits, `_`)
* email in `local@domain.tld` form, at most 100 characters
* password 8-72 bytes (bcrypt reads 72), with a lowercase letter, an uppercase letter and a digit

Failures are `400` with every problem in `message`, joined by `; `.
