#!/usr/bin/env bash
# Runs the k6 load test with a local k6 binary or, when none is installed, the
# grafana/k6 container. Usage: tests/load/run.sh <smoke|load>
#
# Environment: BASE_URL (default http://localhost:8080), LOAD_USERS, SLO_* overrides
# (see tests/load/lib/config.js). A summary is written to tests/load/results/.
set -euo pipefail

cd "$(dirname "$0")/../.."
profile="${1:-smoke}"
export PROFILE="$profile"
export BASE_URL="${BASE_URL:-http://localhost:8080}"
results="tests/load/results"
mkdir -p "$results"

env_args=()
for name in BASE_URL PROFILE LOAD_USERS LOAD_USER_PASSWORD LOAD_INITIAL_BALANCE LOAD_RAMP LOAD_HOLD \
  LOAD_LOGIN_RPS LOAD_SETUP_PAUSE LOAD_RATE_LIMIT_RETRIES LOAD_TOKEN_TTL_MS LOAD_MOVEMENT_CURRENCY \
  SLO_LOGIN_P95_MS SLO_READ_P95_MS SLO_TRANSFER_P95_MS SLO_STATEMENT_P95_MS SLO_ERROR_RATE; do
  if [[ -n "${!name:-}" ]]; then
    env_args+=(-e "$name=${!name}")
  fi
done

if command -v k6 >/dev/null 2>&1; then
  k6 run "${env_args[@]}" --summary-export "$results/$profile-summary.json" tests/load/banking.js
else
  # --network host lets the container reach a stack published on localhost.
  docker run --rm -i --network host --user "$(id -u):$(id -g)" -v "$PWD:/work" -w /work \
    "${K6_IMAGE:-grafana/k6:1.8.3}" run "${env_args[@]}" \
    --summary-export "/work/$results/$profile-summary.json" tests/load/banking.js
fi
