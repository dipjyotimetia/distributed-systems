# knowledge-service (Python, uv)

- Owns document blobs (RustFS/S3 or local) and embeddings. No other service reads its storage directly.
- Run locally: `KNOWLEDGE_STORE=memory STORAGE_BACKEND=local LOCAL_BLOB_ROOT=/tmp/knowledge-blobs uv run uvicorn main:app --port 8093`.
- Tests: `KNOWLEDGE_STORE=memory STORAGE_BACKEND=local uv run pytest`.
- `JWT_SECRET` and `KNOWLEDGE_INTERNAL_TOKEN` (≥32 bytes) have no defaults, and import fails without them. `tests/conftest.py` sets test values. JWTs must carry aud `JWT_AUDIENCE` (default `banking-api`) and iss `JWT_ISSUER` (default `banking-user-service`).
- Visibility: `OWNER` is readable by its owner, `PUBLIC_BANK` by every customer, and `BANK` only by internal callers. The internal token sees everything.
- No CORS unless `KNOWLEDGE_CORS_ORIGINS` (comma-separated) is set. Downloads send `nosniff` and a sandbox CSP.
- MCP over stdio: `uv run python -m mcp_server` (needs `KNOWLEDGE_SERVICE_URL` plus `KNOWLEDGE_USER_TOKEN`, a customer JWT, or `KNOWLEDGE_INTERNAL_TOKEN`). With only the internal token it searches POLICY documents and reads POLICY/PUBLIC_BANK excerpts, unless a tool call passes `case_id`. `uv run mcp dev mcp_server.py` opens the Inspector.
- Schema bootstrap is `migrations/bootstrap.sql`. Seed data is `seed.py` + `seed_data/`.
- The frontend reaches it through the gateway by default (`KNOWLEDGE_VIA_GATEWAY=false` goes direct).
