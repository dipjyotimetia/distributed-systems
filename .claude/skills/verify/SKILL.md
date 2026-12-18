---
name: verify
description: Start the stack from a fresh clone and drive the real user flows headlessly (register, sign in, accounts, idempotent transfer, dispute, statement, KYC, card) to confirm a change works end to end. Use after a change to a user-facing flow, before calling it done.
---

# Verify the running app

Unit tests (`scripts/check.sh`, the `verify-change` skill) show the code compiles and its units behave. This skill shows the change works for a user, through the real request path: Next.js server routes → api-gateway → services.

## 1. Start the stack
```bash
docker compose up -d --build          # builds the services you changed
for i in $(seq 60); do curl -fsS http://localhost:8080/api/v1/health >/dev/null && curl -fsS -o /dev/null http://localhost:3000 && break; sleep 5; done
docker compose ps --format '{{.Name}} {{.Status}}' | grep -viE 'healthy|exited \(0\)'   # anything listed is not ready
```
No `.env` is needed: Compose has dev defaults, `ai-service` runs in fixture mode (no LLM calls), and `certs-init` makes the dev mTLS certs. If a container is unhealthy, `docker compose logs <svc> --tail 100`. If the gateway exits on an OpenTelemetry `ContainerAttributes` error, see `TROUBLESHOOTING.md`.

## 2. Drive the golden path
```bash
sh scripts/demo/walkthrough.sh        # DEMO_BASE_URL defaults to http://localhost:3000
```
It registers a fresh user (so no seed data is needed), opens two accounts, makes a transfer and retries it with the same `Idempotency-Key` (it fails if the retry creates a second transfer), files a dispute, queues a statement, applies for KYC and waits for approval, and issues a card. It exits non-zero on the first failed step.

For a flow it doesn't cover, use the same pattern: `curl -c jar -b jar` against `http://localhost:3000/api/v1/...` after the register and login calls at the top of that script. Go through the frontend's routes, not straight to a service port, so JWT cookies and the gateway's filters apply.

## 3. Check what the user can't see
- Traces: Jaeger at http://localhost:16686. A money movement should show one trace across gateway → transactions → accounts (ledger gRPC).
- Events: the transactions outbox drains (Grafana outbox panel at http://localhost:3001).
- Logs of the services you changed: `docker compose logs <svc> --since 5m | grep -iE 'error|exception'`.

## 4. Report and clean up
Say which steps ran and their output, and which you couldn't run (for example, no Docker in this environment). Never report a step you skipped as passing. Stop the stack with `docker compose down` (no `-v`, which deletes the data volumes).
