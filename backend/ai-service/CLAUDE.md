# ai-service (Python, uv)

- API: `main.py` (FastAPI). Run: `AI_PROVIDER_MODE=fixture uv run uvicorn main:app --port 8084`.
- Worker: `AI_MODE=worker AI_PROVIDER_MODE=fixture uv run python -m temporal.worker`. Task queue `ai-banking` (`temporal/__init__.py`). Workflows, LLM, tools, and guardrails live in `temporal/`.
- Tests: `uv run pytest` (single: `uv run pytest tests/test_x.py::test_name`). `tests/conftest.py` sets dummy keys and leaves `AI_PROVIDER_MODE` unset on purpose: fixture tests set it themselves, and live-path tests mock providers.
- `AI_PROVIDER_MODE` defaults to `live` in code. Compose runs fixture mode. LiteLLM is the optional extra: `uv sync --extra live`. In fixture mode the banking tools are stubbed unless `AI_TOOLS_LIVE` is set.
- Banking tools are read-only. Keep guardrails in `temporal/guardrails.py` in the path of every new tool.
- Generated or copied code (don't hand-edit):
  - `gen/research_pb2*.py` is generated from `contracts/proto/disputes/research.proto`. `scripts/check-contract-drift.sh` diffs it.
  - `temporal/avro/transaction-event.avsc` must stay byte-identical to `contracts/avro/`, because the Docker context is this dir.
  - `*_client/` and `ai_contract/` are openapi-generator style output.
- Replay: `make replay-gate SERVICE=ai-service`.
