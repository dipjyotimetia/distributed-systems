---
name: verify-change
description: Work out and run the scoped checks for the files changed on this branch (per-service tests, version bump, contract regeneration, replay gate) before committing or opening a PR. Use when finishing a change, before a PR, or when asked "what do I need to run?".
---

# Verify a change

Run only what the diff touches; the full monorepo suite takes far longer than one service's and adds nothing for a one-service change.

Start with `bash scripts/check.sh`: it runs the policy checks and unit tests below for the diff. The table also lists the slower checks it leaves to CI; run those when the infrastructure is available.

## 1. Find what changed
```bash
git fetch origin main --quiet
git diff --name-only origin/main...HEAD; git status --porcelain
```
Group the paths by top-level area (`backend/<svc>`, `frontend`, `contracts`, `kubernetes`, `tests`, `scripts`).

## 2. Per area

| Changed | Check |
|---|---|
| `backend/<java-svc>/` (accounts, transactions, api-gateway, payments) | `./gradlew :<svc>:test`. Confirm `serviceVersion` in `backend/<svc>/gradle.properties` is bumped vs `origin/main`: `git diff origin/main -- backend/<svc>/gradle.properties` |
| `backend/<go-svc>/` | `cd backend/<svc> && gofmt -l . && go build ./... && go test ./...`. Set the DB/Temporal env vars from that service's `CLAUDE.md` when infra is available; otherwise say those tests were skipped. disputes-service needs >80% coverage in CI |
| `backend/{ai,knowledge}-service/` | `uv run pytest` in that dir (env from its `CLAUDE.md`) |
| `backend/user-service*/` | `dotnet build backend/user-service && dotnet test backend/user-service-tests` |
| `frontend/` | `npm run lint && npm run format:check && npm test` in `frontend/` |
| `contracts/` | Regenerate per `contracts/CLAUDE.md`, then `bash scripts/check-contract-drift.sh` (needs pinned tools). For `openapi/transactions.yaml` also run `scripts/check-movement-contract.py` |
| `kubernetes/` | `kubectl kustomize kubernetes/overlays/<touched>`, plus `scripts/verify-frontend-isolation.sh` if it touches `local`, `replay` or `provider-isolation` |
| service with a replay suite (`tests/replay/services/<svc>`) | `make replay-gate SERVICE=<svc>` (needs Docker) |

## 3. Policy checks
- No edits to `frontend/package.json` / `simulation-client/package.json` `version`, or to image tags in `kubernetes/base/deployments/*.yaml`.
- No hand edits under `gen/`, `generated/`, `frontend/src/gen/`.
- Any new traffic fixture is consumed by a test.

## 4. Report
List every check as **passed**, **failed** (with output), or **skipped** (with the reason, e.g. "no Postgres available"). Never report a skipped check as passing.
