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

## LLM provider

Temporal workflows don't pick a provider; the worker does. Set `AI_LLM_PROVIDER` (`openai` by default, or `anthropic`, `gemini`, `xai`, `openrouter`) and, optionally, `AI_LLM_MODEL` (for example `anthropic/claude-opus-5-5`; the Anthropic default is `anthropic/claude-sonnet-5-5`). `AI_LLM_MAX_TOKENS` overrides every per-call token ceiling.

## Tests

```bash
uv sync
AI_PROVIDER_MODE=fixture uv run pytest
```

## Worker

```bash
AI_MODE=worker AI_PROVIDER_MODE=fixture uv run python -m temporal.worker
```

## Agent payments

Mandate-bound payments (`agentPaymentV1`, tools `list_mandates` / `propose_payment`, endpoints under `/api/v1/agent/payments`) are on by default; set `AGENT_PAYMENTS_ENABLED=false` on ai-service and ai-worker to remove the tools and make the endpoints return 503. `AGENT_PAYMENT_CONFIRM_TIMEOUT_SECONDS` (ai-worker, default 900) bounds the customer step-up wait. ai-service verifies the caller JWT itself (`JWT_SECRET`, optional `JWT_SECRET_PREVIOUS`). Spec: `docs/specs/ai-agents/design.md` section 1.4.

## Ops incident triage copilot

Prometheus alert -> Alertmanager -> `POST /api/v1/ops/alerts` (bearer `OPS_WEBHOOK_TOKEN`, 503 if unset)
-> workflow `opsIncidentTriageV1` (id `ops-incident-{fingerprint}-{startsAt epoch}`) -> read-only
evidence (`queryPrometheus`, `findErrorTraces`, `findErrorLogs`: GET only, fixed templates, service
label validated against `^[a-zA-Z0-9_.:-]{1,64}$`) -> `IncidentBrief` written by the model behind the
guardrail, with a deterministic fallback. Reads: `GET /api/v1/ops/incidents[/{id}]` need an ADMIN JWT
(`JWT_SECRET` must be set). The worker needs `PROMETHEUS_URL`, `JAEGER_QUERY_URL`, `LOKI_URL`
(optional `PROMETHEUS_PUBLIC_URL` / `JAEGER_PUBLIC_URL` for browser-reachable evidence links).
The copilot only suggests runbook steps; it never runs commands. Spec: `docs/specs/ai-agents/design.md`.
