#!/usr/bin/env bash
# Set BACKWARD compatibility on every Avro subject ({topic}-value, see contracts/avro/README.md).
# Idempotent: PUT /config/{subject} works before the subject has any schema registered.
#
# Usage: scripts/schema-registry-compat.sh [registry-url]
#   registry-url defaults to $SCHEMA_REGISTRY_URL, then http://localhost:18082 (Compose host port).
# Inside the Compose network use http://redpanda:8081.
set -euo pipefail

registry="${1:-${SCHEMA_REGISTRY_URL:-http://localhost:18082}}"
registry="${registry%/}"
level="${SCHEMA_COMPATIBILITY:-BACKWARD}"
subjects=(
  transaction-events-value
  payment-events.v1-value
  movement-lifecycle-v1-value
)

for attempt in $(seq 1 30); do
  if curl -fsS "$registry/subjects" >/dev/null 2>&1; then
    break
  fi
  if [[ "$attempt" == 30 ]]; then
    echo "Schema Registry at $registry is not reachable" >&2
    exit 1
  fi
  sleep 2
done

for subject in "${subjects[@]}"; do
  curl -fsS -X PUT -H 'Content-Type: application/vnd.schemaregistry.v1+json' \
    --data "{\"compatibility\": \"$level\"}" "$registry/config/$subject" >/dev/null
  echo "$subject: $level"
done
