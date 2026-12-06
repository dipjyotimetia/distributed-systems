#!/usr/bin/env bash
# Regenerate checked-in internal gRPC stubs and Go OpenAPI servers, then diff.
set -euo pipefail
cd "$(dirname "$0")/.."
generated="$(mktemp -d)"
mkdir -p "$generated/cards" "$generated/disputes" "$generated/ai" "$generated/kyc"
export PATH="$(go env GOPATH)/bin:$PATH"

protoc -I contracts/proto/ledger \
  --go_out="$generated/cards" --go_opt=module=github.com/dipjyotimetia/distributed-systems/backend/cards-service \
  --go-grpc_out="$generated/cards" --go-grpc_opt=module=github.com/dipjyotimetia/distributed-systems/backend/cards-service \
  contracts/proto/ledger/ledger.proto
diff -ru backend/cards-service/gen/ledger "$generated/cards/gen/ledger"

protoc -I contracts/proto \
  --go_out="$generated/cards" --go_opt=module=github.com/dipjyotimetia/distributed-systems/backend/cards-service \
  --go-grpc_out="$generated/cards" --go-grpc_opt=module=github.com/dipjyotimetia/distributed-systems/backend/cards-service \
  contracts/proto/cards/cards.proto
diff -ru backend/cards-service/gen/cards "$generated/cards/gen/cards"

protoc -I contracts/proto/kyc \
  --go_out="$generated/kyc" --go_opt=module=github.com/dipjyotimetia/distributed-systems/backend/kyc-service \
  --go-grpc_out="$generated/kyc" --go-grpc_opt=module=github.com/dipjyotimetia/distributed-systems/backend/kyc-service \
  contracts/proto/kyc/kyc.proto
diff -ru backend/kyc-service/gen "$generated/kyc/gen"

protoc -I contracts/proto/transactions \
  --go_out="$generated/disputes" --go_opt=module=github.com/dipjyotimetia/distributed-systems/backend/disputes-service \
  --go-grpc_out="$generated/disputes" --go-grpc_opt=module=github.com/dipjyotimetia/distributed-systems/backend/disputes-service \
  contracts/proto/transactions/query.proto
protoc -I contracts/proto/disputes \
  --go_out="$generated/disputes" --go_opt=module=github.com/dipjyotimetia/distributed-systems/backend/disputes-service \
  --go-grpc_out="$generated/disputes" --go-grpc_opt=module=github.com/dipjyotimetia/distributed-systems/backend/disputes-service \
  contracts/proto/disputes/research.proto
diff -ru backend/disputes-service/gen "$generated/disputes/gen"

# Prefer uv for Python tooling (matches ai-service / knowledge-service).
if command -v uv >/dev/null 2>&1; then
  PY=(uv run --with 'grpcio-tools==1.83.2' python)
else
  PY=(python3)
fi
"${PY[@]}" -m grpc_tools.protoc -I contracts/proto/disputes \
  --python_out="$generated/ai" --grpc_python_out="$generated/ai" contracts/proto/disputes/research.proto
"${PY[@]}" - <<PY
from pathlib import Path
path = Path("$generated/ai/research_pb2_grpc.py")
path.write_text(path.read_text().replace("import research_pb2 as research__pb2", "from gen import research_pb2 as research__pb2"))
PY
diff -ru backend/ai-service/gen/research_pb2.py "$generated/ai/research_pb2.py"
diff -ru backend/ai-service/gen/research_pb2_grpc.py "$generated/ai/research_pb2_grpc.py"

oapi-codegen -generate types,std-http-server -package api -o "$generated/notifications.go" contracts/openapi/notifications.yaml
"${PY[@]}" - <<PY
from pathlib import Path
path = Path("$generated/notifications.go")
text = path.read_text()
for old, new in {
    "func Handler(": "func OpenAPIHandler(",
    "return HandlerWithOptions": "return OpenAPIHandlerWithOptions",
    "func HandlerFromMux(": "func OpenAPIHandlerFromMux(",
    "func HandlerFromMuxWithBaseURL(": "func OpenAPIHandlerFromMuxWithBaseURL(",
    "func HandlerWithOptions(": "func OpenAPIHandlerWithOptions(",
}.items():
    text = text.replace(old, new)
path.write_text(text)
PY
diff -ru backend/notification-service/internal/api/openapi.gen.go "$generated/notifications.go"
oapi-codegen -generate types,std-http-server -package httpapi -o "$generated/disputes.go" contracts/openapi/disputes.yaml
diff -ru backend/disputes-service/internal/httpapi/openapi.gen.go "$generated/disputes.go"
oapi-codegen -generate types,std-http-server -package httpapi -o "$generated/openbanking.go" contracts/openapi/openbanking.yaml
diff -ru backend/openbanking-service/internal/httpapi/openapi.gen.go "$generated/openbanking.go"
oapi-codegen -generate types,std-http-server -package contract -o "$generated/kyc-audit.go" contracts/openapi/kyc-audit.yaml
diff -ru backend/kyc-service/internal/auditapi/contract/openapi.gen.go "$generated/kyc-audit.go"
bash scripts/generate-openapi-temporal-clients.sh "$generated/temporal"
diff -ru tests/integration/temporal/openapi "$generated/temporal"
# ai-service OpenAPI clients (python) and contract server stubs (python-fastapi).
bash scripts/generate-openapi-ai-clients.sh "$generated/ai-openapi"
for package in transactions_client accounts_client disputes_client ai_contract; do
  diff -ru -x __pycache__ "backend/ai-service/$package" "$generated/ai-openapi/$package"
done
# ai-service ships its own copy of the transaction-event schema (Docker context is backend/ai-service).
diff -u contracts/avro/transaction-event.avsc backend/ai-service/temporal/avro/transaction-event.avsc
echo "contract stubs match"
