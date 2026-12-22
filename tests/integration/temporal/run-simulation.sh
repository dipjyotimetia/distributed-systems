#!/usr/bin/env bash
# Runs every simulated journey against a disposable full stack, then checks in Temporal that the
# workflows behind them completed. This is the only check that runs the AI workflows for real.
set -euo pipefail

cd "$(dirname "$0")/../../.."
suite=tests/integration/temporal
project="simulation-$(openssl rand -hex 8)"
compose=(docker compose -p "$project" --profile simulation -f docker-compose.yml -f "$suite/stack/compose.yml" -f "$suite/stack/simulation.compose.yml")
if [[ -n "${ACTIONS_RESULTS_URL:-}" && -n "${ACTIONS_RUNTIME_TOKEN:-}" ]]; then
  # Reuse the CI image build cache (see the file's header).
  compose+=(-f "$suite/stack/ci-cache.compose.yml")
fi
services=(
  frontend notification-service provider-fixtures knowledge-service cards-service openbanking-service
  kyc-service kyc-worker disputes-service disputes-worker statement-worker ai-service ai-worker
)

cleanup() {
  local status=$?
  if [[ "$status" != 0 ]]; then
    "${compose[@]}" ps -a || true
    "${compose[@]}" logs --tail 60 "${services[@]}" user-service accounts-service transactions-service fraud-service api-gateway disputes-temporal || true
  fi
  "${compose[@]}" down --volumes --remove-orphans --rmi local >/dev/null 2>&1 || true
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Registries and package indexes fail now and then.
retry() {
  local attempt
  for attempt in 1 2 3 4; do
    if "$@"; then
      return 0
    fi
    echo "Attempt $attempt failed: ${*: -4}" >&2
    sleep $((attempt * 15))
  done
  "$@"
}
retry "${compose[@]}" build --with-dependencies "${services[@]}" simulation-client
retry "${compose[@]}" up -d --no-build --wait --wait-timeout 300 "${services[@]}"

# The gateway answers before the services behind it do, so ask each one through it.
gateway="http://$("${compose[@]}" port api-gateway 8080)"
for service in user accounts transactions; do
  curl -fsS --retry 60 --retry-delay 2 --retry-all-errors --max-time 5 "$gateway/api/v1/$service-service/health" >/dev/null 2>&1 || {
    echo "$service-service did not become ready" >&2
    exit 1
  }
done

staff="$("${compose[@]}" exec -T postgres psql -XqAt -v ON_ERROR_STOP=1 -U postgres -d banking_app -c "
  WITH staff AS (
    UPDATE user_service.users SET roles = 'ADMIN' WHERE username IN ('harper.clark.001', 'ava.thompson.002') RETURNING id
  ) SELECT string_agg(id::text, ',' ORDER BY id) FROM staff")"
# simulation.compose.yml names these ids as the operators.
if [[ "$staff" != 1,2 ]]; then
  echo "The staff have ids '$staff', expected 1,2" >&2
  exit 1
fi

simulate() {
  "${compose[@]}" run --rm --no-deps -T simulation-client check -strict "$@"
}
# One journey at a time: they share one address, which the gateway limits to a few sign-ins a second.
simulate -parallel 1
simulate poison-event

"${compose[@]}" exec -T disputes-temporal temporal workflow list --address 127.0.0.1:7233 --limit 1000 --output json |
  python3 "$suite/verify-simulation-workflows.py"
