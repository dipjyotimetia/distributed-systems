# Open banking (CDR-style data sharing)

`openbanking-service` (Go, `backend/openbanking-service`) lets a customer share read-only account data with a registered third party, the way the Australian Consumer Data Right does. The customer grants a consent for chosen accounts and scopes for at most 12 months and can revoke it at any time. The third party (the data recipient) then reads accounts and transactions from CDR-shaped endpoints.

The HTTP contract is `contracts/openapi/openbanking.yaml`. The service listens on `:8097` (metrics on `:9097`) and is not behind the gateway: recipients authenticate with their own tokens, not a customer JWT, so the gateway's JWT filter does not apply to them.

This is a simplified profile for the playground, not a CDR implementation. See [Differences from the real CDR](#differences-from-the-real-cdr).

## Model

| Thing | Notes |
|---|---|
| Data recipient | Registered by an administrator (`OPENBANKING_ADMIN_IDS`). Has a `client_id` and either a client secret (only its SHA-256 is stored, the secret is shown once) or an mTLS client identity (certificate subject common name). |
| Consent | Customer id, recipient, scopes, selected account ids, status `ACTIVE` / `REVOKED` / `EXPIRED`, `created_at`, `expires_at`, `revoked_at`. The sharing period is at most 365 days, enforced in the handler, in `domain.NewConsent` and by a database check constraint. |
| Scopes | `bank:accounts.basic:read` and `bank:transactions:read`. As in the CDR, transactions require the basic account scope as well. |
| Data access audit | One row in `openbanking.data_access_log` per recipient data request that reaches the consent check: consent, recipient, customer, path, account id, `GRANTED` / `DENIED`, reason, HTTP status, time. |

Data lives in the `openbanking` schema, owned by the `openbanking_service_user` role. `kubernetes/base/database/openbanking-bootstrap.sql` creates the role and schema (the `openbanking-schema` Compose service and the `banking-service-db-bootstrap` Kubernetes job run it), the same pattern as KYC and cards. The service never reads another service's tables.

## Flow

```
customer ──JWT──▶ POST /api/v1/openbanking/consents          (recipient, scopes, accounts, duration)
recipient ──client credentials + consent_id──▶ POST /cds-au/v1/token  ──▶ 5 minute token bound to the consent
recipient ──token, x-v──▶ GET /cds-au/v1/banking/accounts
                          GET /cds-au/v1/banking/accounts/{id}/transactions
customer ──JWT──▶ POST /api/v1/openbanking/consents/{id}/revoke   (effective on the next call)
customer ──JWT──▶ GET  /api/v1/openbanking/consents/{id}/data-access
```

### Customer endpoints (`/api/v1/openbanking`)

The customer JWT is validated like the other Go services validate `JWT_SECRET`: HS256 only, `exp` required, the user id comes from the `userId` claim. Tokens carrying an `act` claim or the `openbanking-internal` / `openbanking-cds` audience are refused, so a token this service minted cannot be replayed here.

- `POST /recipients` (administrators): register a recipient. Returns `clientId` and, unless `mtlsSubject` is given, a one-time `clientSecret`.
- `POST /consents`: body `recipientClientId`, `scopes`, `accountIds`, `sharingDuration` (seconds, at most 31 536 000). The accounts are checked against the customer's own accounts by calling the accounts API as that customer.
- `GET /consents`: the customer's consents. A consent past `expires_at` reports `EXPIRED` even before the background sweep stores it.
- `POST /consents/{id}/revoke`: idempotent. Another customer's consent is a 404. An expired consent stays `EXPIRED`.
- `GET /consents/{id}/data-access`: the audit of recipient reads, newest first.

### Recipient token endpoint

`POST /cds-au/v1/token` (form body): `grant_type=client_credentials`, `consent_id`, and the recipient's credentials. Credentials are `client_id` + `client_secret` (HTTP Basic or form fields), or a verified mTLS client certificate whose subject common name matches the registration (the server asks for a client certificate and verifies it against `OPENBANKING_TLS_CLIENT_CA_FILE` when one is presented). The recipient must own the consent and the consent must be `ACTIVE` and unexpired. The response is a bearer token (default 5 minutes, `scope` and `cdr_arrangement_id` set) signed with `OPENBANKING_TOKEN_SECRET`, which must differ from `JWT_SECRET`.

### CDR endpoints (`/cds-au/v1/banking`)

- `GET /accounts` needs `bank:accounts.basic:read`. It returns only the accounts selected in the consent.
- `GET /accounts/{accountId}/transactions` needs `bank:transactions:read` and an account in the consent (anything else is 404 `InvalidBankingAccount`). Query: `oldest-time`, `newest-time` (RFC 3339; the defaults follow the CDR, 90 days back from now). Only completed transactions are shared. Amounts are signed strings from the account's point of view, so debits are negative.

Both follow the CDR envelope: `data`, `links` (`self`, `first`, `prev`, `next`, `last`) and `meta` (`totalRecords`, `totalPages`). Pagination uses `page` (1-based, default 1) and `page-size` (default 25, at most 1000); a page beyond the last is 422. Versioning uses `x-v` (default and only value 1; a higher value gets 406) and `x-min-v`; every response echoes `x-v`. Errors use the CDR `{"errors":[{code,title,detail}]}` body with `urn:au-cds:error:...` codes modelled on the register but not guaranteed to match it one for one.

Set `OPENBANKING_PUBLIC_URL` to the externally visible base URL so the `links` are correct behind a proxy. Otherwise the request `Host` is used.

## What is checked on every data request

Nothing about the consent is trusted from the token except its id. For each request the service loads the consent and the recipient from the database and checks, in order:

1. The token verifies (signature, expiry, audience, issuer) and names a consent.
2. The token's recipient is the consent's recipient, and that recipient is active.
3. The consent's stored status is not `REVOKED` and it is not past `expires_at`.
4. The consent holds the endpoint's scope.
5. The requested account is one of the consent's selected accounts (the accounts list is filtered to them).

Because there is no cache, a revocation applies to the very next call, even for a token issued earlier. Every request that identifies a consent writes an audit row. If that write fails the response is withheld (500), so a read never happens unrecorded.

## How data is fetched

There is no gRPC method that lists a customer's accounts or transactions: the ledger's `GetAccount` and the transactions `GetTransaction` return identity fields only, and the services' schemas are private. The service therefore calls the existing HTTP APIs of `accounts-service` (`GET /api/v1/accounts`) and `transactions-service` (`GET /api/v1/transactions?accountId=...&status=COMPLETED`) directly (`ACCOUNTS_SERVICE_URL`, `TRANSACTIONS_SERVICE_URL`), not through the gateway, which stays customer-facing.

Those services authenticate a customer JWT and scope everything to its `userId`. So for each request the service mints a one-minute JWT for the consenting customer, signed with `JWT_SECRET`, with:

- `userId` = the consenting customer (this is what the downstream services scope on),
- `act.sub` = the recipient's client id, `sub` = `openbanking:<client id>`,
- `aud` = `openbanking-internal`, `roles` = `OPENBANKING_READ`, `scope` = `read-only`, and a `jti`.

Trade-off: the accounts and transactions services verify the signature and `userId` but do not read `aud`, `act` or the role, so the token is not technically limited to reads. A holder of `JWT_SECRET` can already mint any customer token, so this widens nothing for them; what it adds is a token that is short-lived, never leaves the pod-to-pod hop, and is attributable to a recipient in traces. The read-only guarantee is enforced here: the client only issues `GET`, only after the consent checks, and returns a fixed projection (no `userId`, no balance). A hardened design would give the downstream services a dedicated read-only service identity that checks `aud` / `act` (or use a token-exchange endpoint), so a stolen internal token could not be used for writes. The service also never forwards the customer's own token, because it does not have one at recipient-call time.

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `DATABASE_URL` | Compose Postgres | Own schema and role (`openbanking_service_user`). |
| `JWT_SECRET` | required | Validates customer JWTs and signs internal tokens. |
| `OPENBANKING_TOKEN_SECRET` | required | Signs recipient tokens. Must differ from `JWT_SECRET`; no fallback. |
| `OPENBANKING_ADMIN_IDS` | empty | Comma-separated user ids that may register recipients. Empty means nobody can. |
| `OPENBANKING_PUBLIC_URL` | request host | Base of the pagination `links`. |
| `ACCOUNTS_SERVICE_URL`, `TRANSACTIONS_SERVICE_URL` | `http://accounts-service:8080`, `http://transactions-service:8080` | Upstream bank APIs. |
| `HTTP_PORT`, `METRICS_PORT` | `8097`, `9097` | |
| `OPENBANKING_TLS_CERT_FILE`, `OPENBANKING_TLS_KEY_FILE`, `OPENBANKING_TLS_CLIENT_CA_FILE` | off | Serve HTTPS and accept mTLS recipients. |

The Compose and Kubernetes dev secrets are placeholders, like the other dev secrets in this repo: replace them for any real cluster. The Kubernetes secret `banking-openbanking-token-secret` is separate from `banking-jwt-secret`.

## Trying it locally

```sh
export OPENBANKING_ADMIN_IDS=1       # the user id that may register recipients
docker compose up -d
# ADMIN, ALICE are customer JWTs from POST /api/v1/users/login
curl -s -X POST localhost:8097/api/v1/openbanking/recipients -H "Authorization: Bearer $ADMIN" \
  -H 'Content-Type: application/json' -d '{"name":"Budget App"}'      # clientId, clientSecret
curl -s -X POST localhost:8097/api/v1/openbanking/consents -H "Authorization: Bearer $ALICE" \
  -H 'Content-Type: application/json' \
  -d '{"recipientClientId":"rcp_...","scopes":["bank:accounts.basic:read","bank:transactions:read"],"accountIds":[1],"sharingDuration":86400}'
curl -s -X POST localhost:8097/cds-au/v1/token -d grant_type=client_credentials \
  -d client_id=rcp_... -d client_secret=... -d consent_id=<consent id>
curl -s localhost:8097/cds-au/v1/banking/accounts -H "Authorization: Bearer $TOKEN" -H 'x-v: 1'
```

## Tests

`cd backend/openbanking-service && go test ./...` runs the handler tests (consent lifecycle, scope and account enforcement, revoked and expired denial, envelope and pagination shape, version negotiation, token validation, mTLS identity, audit, audit-failure fail-closed) on an in-memory repository and a fake bank. The store tests and `TestPostgresEndToEnd` run only when `OPENBANKING_TEST_DATABASE_URL` is set (CI sets it to the shared Postgres service, as for KYC). They use the superuser or the `openbanking_service_user` role and do not delete other rows, so they can share a database.

## Differences from the real CDR

| Real CDR | This service |
|---|---|
| FAPI 1.0 Advanced: PAR, authorisation code + PKCE, `private_key_jwt` or mTLS client auth, sender-constrained tokens | `client_credentials` with a client secret or an mTLS certificate subject, and a `consent_id` request parameter. No redirect or customer authorisation UI: the customer creates the consent through the authenticated API. |
| Dynamic Client Registration against the CDR Register; accreditation and software statements | Administrator-registered recipients. |
| Pairwise account identifiers, many more clusters (balances, detail, payees, direct debits, scheduled payments), a full product model | Raw account ids, two scopes, fixed account projection. The transaction `type` is a coarse mapping of DEPOSIT / WITHDRAWAL / TRANSFER. |
| Consent amendment, CDR receipts, joint-account preferences, data-holder dashboards, metrics reporting to the regulator | Create, list, revoke, audit. |
| Error codes from the published register | Names modelled on it. |

## Operational notes

- A background sweep marks `ACTIVE` consents past `expires_at` as `EXPIRED` every minute. Enforcement does not depend on it.
- The audit table grows with every read. There is no retention job yet.
- Client secrets are 256-bit random values, so a single SHA-256 is an adequate stored verifier. A user-chosen secret would need a password hash.
- The token endpoint has no rate limiting of its own; put the service behind the edge rate limiting before exposing it.
