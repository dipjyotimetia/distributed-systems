# ai-service

Multi-provider chat, Temporal banking agent, and dispute research.

Python deps are managed with **uv** only (`pyproject.toml` + `uv.lock`).

## Local

```bash
cd backend/ai-service
uv sync
AI_PROVIDER_MODE=fixture uv run uvicorn main:app --port 8084
```

Optional live LLM extras:

```bash
uv sync --extra live
```

## Tests

```bash
uv sync
AI_PROVIDER_MODE=fixture uv run pytest
```

## Worker

```bash
AI_MODE=worker AI_PROVIDER_MODE=fixture uv run python -m temporal.worker
```

## Ops incident triage copilot

Prometheus alert -> Alertmanager -> `POST /api/v1/ops/alerts` (bearer `OPS_WEBHOOK_TOKEN`, 503 if unset)
-> workflow `opsIncidentTriageV1` (id `ops-incident-{fingerprint}-{startsAt epoch}`) -> read-only
evidence (`queryPrometheus`, `findErrorTraces`, `findErrorLogs`: GET only, fixed templates, service
label validated against `^[a-zA-Z0-9_.:-]{1,64}$`) -> `IncidentBrief` written by the model behind the
guardrail, with a deterministic fallback. Reads: `GET /api/v1/ops/incidents[/{id}]` need an ADMIN JWT
(`JWT_SECRET` must be set). The worker needs `PROMETHEUS_URL`, `JAEGER_QUERY_URL`, `LOKI_URL`
(optional `PROMETHEUS_PUBLIC_URL` / `JAEGER_PUBLIC_URL` for browser-reachable evidence links).
The copilot only suggests runbook steps; it never runs commands. Spec: `docs/specs/ai-agents/design.md`.
