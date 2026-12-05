# knowledge-service (Python, uv)

- Owns document blobs (RustFS/S3 or local) and embeddings. No other service reads its storage directly.
- Run locally: `KNOWLEDGE_STORE=memory STORAGE_BACKEND=local LOCAL_BLOB_ROOT=/tmp/knowledge-blobs uv run uvicorn main:app --port 8093`.
- Tests: `KNOWLEDGE_STORE=memory STORAGE_BACKEND=local uv run pytest`.
- MCP over stdio: `uv run python -m mcp_server` (needs `KNOWLEDGE_SERVICE_URL` and `KNOWLEDGE_INTERNAL_TOKEN`). `uv run mcp dev mcp_server.py` opens the Inspector.
- Schema bootstrap is `migrations/bootstrap.sql`. Seed data is `seed.py` + `seed_data/`.
- The frontend reaches it through the gateway by default (`KNOWLEDGE_VIA_GATEWAY=false` goes direct).
