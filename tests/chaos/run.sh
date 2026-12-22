#!/usr/bin/env bash
# Brings up the Compose stack with the Toxiproxy overlay, runs the fault-injection
# test and tears the stack down. Usage: tests/chaos/run.sh [scenario-substring...]
#
# FRAUD_FAIL_OPEN=false runs the fail-closed variant of the fraud scenario.
# KEEP_STACK=1 leaves the stack running afterwards.
set -euo pipefail

cd "$(dirname "$0")/../.."
export COMPOSE_FILES="docker-compose.yml docker-compose.chaos.yml"
export FRAUD_FAIL_OPEN="${FRAUD_FAIL_OPEN:-true}"
compose=(docker compose -p "${COMPOSE_PROJECT_NAME:-banking-chaos}" -f docker-compose.yml -f docker-compose.chaos.yml)
export COMPOSE_PROJECT_NAME="${COMPOSE_PROJECT_NAME:-banking-chaos}"

cleanup() {
  local status=$?
  if [[ "$status" != 0 ]]; then
    "${compose[@]}" ps -a || true
    "${compose[@]}" logs --tail 80 user-service api-gateway transactions-service accounts-service || true
  fi
  if [[ "${KEEP_STACK:-0}" != 1 ]]; then
    "${compose[@]}" down --volumes --remove-orphans >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

# The chaos stack publishes the same host ports as the default one (gateway 8080,
# Postgres 5432, ...). Stop the default stack first: `docker compose down`.
if curl -fsS --max-time 2 http://localhost:8080/actuator/health >/dev/null 2>&1; then
  echo "Something already answers on localhost:8080. Stop the default stack (docker compose down) before make chaos-compose." >&2
  exit 1
fi

services=(postgres redpanda toxiproxy accounts-service transactions-service fraud-service user-service api-gateway)
"${compose[@]}" up -d --build "${services[@]}"

# The gateway answers before the services behind it do, so ask each one through it.
ready() {
  local service
  for service in user accounts transactions; do
    curl -fsS --max-time 5 "http://localhost:8080/api/v1/$service-service/health" >/dev/null || return 1
  done
}
echo "waiting for the services behind the gateway..."
for _ in $(seq 1 90); do
  if ready 2>/dev/null; then
    break
  fi
  sleep 3
done
ready

mkdir -p tests/chaos/results
python3 tests/chaos/chaos_test.py "$@" 2>&1 | tee tests/chaos/results/last-run.txt
exit "${PIPESTATUS[0]}"
