# frontend/ (Next.js 16)

Loaded when you work under `frontend/`. Root `CLAUDE.md` has the cross-repo picture.

## Commands (run from `frontend/`; `npm ci` first)
- Lint / format: `npm run lint` (eslint `src`), `npm run format:check`. A Claude hook runs prettier on edited files when `node_modules` exists.
- Unit: `npm test`. Single test: `npx jest src/app/api/v1/kyc/__tests__/route.test.ts -t 'name'`. CI uses `make test-frontend` (coverage, global threshold 30%).
- E2E as CI runs it: `npx playwright test --config=playwright.config.ci.ts` (builds and serves on :3100 with backends unreachable, so tests must mock with `page.route`).
  - `playwright.config.ts` (`npm run test:e2e`) uses `tests/e2e/`, not `e2e/`. `real-backend` / `deployment` configs need live services.
  - `npm run test:e2e:ci` runs nothing, and `make test-e2e` prompts interactively. Don't use either from an agent.
- Node: `engines` and CI use Node 26.13.1. `.nvmrc` (20) is stale.

## Layout
- `src/app/api/**/route.ts`: server route handlers. Tests live next to them in `__tests__/`. Pages are `src/app/<feature>/page.tsx`.
- `src/lib/api/*-proxy.ts`: gateway proxies (`API_GATEWAY_URL`, default `http://localhost:8080`).
- `src/lib/grpc/banking.ts`: KYC and cards gRPC clients (`KYC_GRPC_ADDR`, `CARDS_GRPC_ADDR`). They forward the incoming `authorization` header. `http.ts` maps gRPC codes to HTTP status, and `mtls.ts` handles `MTLS_*`.
- `src/lib/auth/session.ts`: HttpOnly cookies. The refresh cookie is path-scoped to `/api/v1/users/refresh`, and clearing must use the same path.
- `src/proxy.ts`: Next 16 proxy (replaces middleware). It copies the session cookie into `Authorization: Bearer` for `/api/*`.

- `src/lib/api/banking-request.ts`: JSON calls that throw a `BankingError` with the problem `code` and `field`. `refused` tells a definite no from an unknown outcome; keep the idempotency key on an unknown outcome.
- `/payments` is the payee hub (BSB, PayID, BPAY). The clearing overlay's form is `/payments/clearing`, live only with `OUTBOUND_PAYMENTS_ENABLED=true`.

## Rules
- The browser uses relative URLs only. Never add `NEXT_PUBLIC_API_URL` or call backends from client components.
- `src/gen/` is generated. Don't hand-edit it.
  - kyc/cards: `bash scripts/frontend-proto.sh` (buf 1.75.0, needs `npm ci`).
  - `openapi/{transactions,accounts,payments,disputes}`: `scripts/generate-openapi-financial-clients.sh`.
  - `openapi/{ai,gateway,notifications,users}` is not imported or regenerated.
- Never edit the `version` field in `package.json`. CI syncs it from `VERSION`.
- `scripts/verify-frontend-isolation.sh` checks the *Kubernetes* overlays and pins next/react versions in `package-lock.json`. Bumping next/react means updating that script too.
