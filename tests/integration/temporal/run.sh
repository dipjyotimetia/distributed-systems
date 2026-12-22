#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/../../.."
suite=tests/integration/temporal
pull_infrastructure_images() {
  # Retry registry access before starting the stack.
  bash scripts/ci/docker-pull-retry.sh \
    temporalio/temporal:1.11.0 \
    postgres:19.0-alpine \
    mongo:9.0.9 \
    redis:8.12.2-alpine \
    docker.redpanda.com/redpandadata/redpanda:v26.2.2
}

if [[ -z "${MICROSVC_SCENARIO:-}" ]]; then
  # Reuse project-scoped images while each scenario starts with fresh volumes.
  export MICROSVC_SHARED_PROJECT="${MICROSVC_SHARED_PROJECT:-temporal-$(openssl rand -hex 8)}"
  export MICROSVC_KEEP_IMAGES=1
  suite_compose=(docker compose -p "$MICROSVC_SHARED_PROJECT" -f docker-compose.yml -f "$suite/stack/compose.yml")
  if [[ -n "${ACTIONS_RESULTS_URL:-}" && -n "${ACTIONS_RUNTIME_TOKEN:-}" ]]; then
    # Reuse the CI image build cache (see the file's header).
    suite_compose+=(-f "$suite/stack/ci-cache.compose.yml")
  fi
  build_services=(frontend notification-service)
  if [[ -z "${TEMPORAL_TEST_UI_PORT:-}" ]]; then
    build_services+=(ai-service provider-fixtures statement-worker kyc-service kyc-worker cards-service openbanking-service)
    if [[ "${MICROSVC_BROWSER:-0}" == 1 ]]; then
      suite_compose+=(-f "$suite/stack/disputes.compose.yml")
      build_services+=(disputes-worker)
    fi
  fi
  cleanup_suite() {
    "${suite_compose[@]}" down --volumes --remove-orphans --rmi local >/dev/null 2>&1 || true
  }
  trap cleanup_suite EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM

  pull_infrastructure_images
  for attempt in 1 2 3 4 5; do
    if "${suite_compose[@]}" build --with-dependencies "${build_services[@]}"; then
      break
    fi
    if (( attempt == 5 )); then
      exit 1
    fi
    echo "Compose image build failed (attempt $attempt); retrying..." >&2
    sleep $((attempt * 15))
  done
  export MICROSVC_IMAGES_PREPARED=1

  status=0
  # Every scenario gets its own report; an explicit MICROSVC_REPORT is used as
  # the base name and the scenario name is appended to it.
  run_scenario() {
    MICROSVC_SCENARIO="$1" MICROSVC_REPORT_SUFFIX="$1" bash "$suite/run.sh" || status=$?
  }
  run_scenario transfer-worker-replacement
  if [[ -z "${TEMPORAL_TEST_UI_PORT:-}" ]]; then
    run_scenario identity
    run_scenario ledger
    run_scenario consumer-recovery
    run_scenario statement-export
    run_scenario statement-jobs
    run_scenario kyc-cards
    run_scenario ai
    if [[ "${MICROSVC_BROWSER:-0}" == 1 ]]; then
      run_scenario disputes
    fi
  fi
  exit "$status"
fi
if [[ "$MICROSVC_SCENARIO" == statement-export ]]; then
  export MICROSVC_STATEMENT_BUCKET=statements-test
fi
if [[ "$MICROSVC_SCENARIO" == consumer-recovery ]]; then
  export MICROSVC_FAILED_PROVIDER=slack
fi
project="${MICROSVC_SHARED_PROJECT:-temporal-$(openssl rand -hex 8)}"
report="${MICROSVC_REPORT:-$PWD/$suite/results/$project-$MICROSVC_SCENARIO.json}"
if [[ -n "${MICROSVC_REPORT_SUFFIX:-}" && -n "${MICROSVC_REPORT:-}" ]]; then
  report="${report%.json}-$MICROSVC_REPORT_SUFFIX.json"
fi
export MICROSVC_REPORT="$report"

compose=(docker compose -p "$project" -f docker-compose.yml -f "$suite/stack/compose.yml")
if [[ -n "${ACTIONS_RESULTS_URL:-}" && -n "${ACTIONS_RUNTIME_TOKEN:-}" ]]; then
  compose+=(-f "$suite/stack/ci-cache.compose.yml")
fi
if [[ "$MICROSVC_SCENARIO" == disputes ]]; then
  compose+=(-f "$suite/stack/disputes.compose.yml")
fi
if [[ "$MICROSVC_SCENARIO" == consumer-recovery ]]; then
  compose+=(-f "$suite/stack/recovery.compose.yml")
fi
if [[ "$MICROSVC_SCENARIO" == statement-jobs ]]; then
  compose+=(-f "$suite/stack/statements.compose.yml")
fi
if [[ "$MICROSVC_SCENARIO" == kyc-cards ]]; then
  compose+=(-f "$suite/stack/kyc.compose.yml")
fi
mkdir -p "$(dirname "$report")"
printf '{"scenario":"%s","workflow_passed":false}\n' "$MICROSVC_SCENARIO" >"$report"
stage=docker
browser_verdict=skipped
cleanup() {
  local status=$?
  local cleanup_passed=true
  if [[ "$status" != 0 ]]; then
    "${compose[@]}" ps -a || true
    "${compose[@]}" logs --tail 60 frontend api-gateway user-service accounts-service transactions-service ai-service notification-service || true
    if [[ "$MICROSVC_SCENARIO" == disputes ]]; then
      "${compose[@]}" logs --tail 40 postgres disputes-schema disputes-service disputes-worker disputes-temporal statement-worker || true
    fi
    if [[ "$MICROSVC_SCENARIO" == statement-jobs ]]; then
      "${compose[@]}" logs --tail 40 statement-worker disputes-temporal || true
    fi
    if [[ "$MICROSVC_SCENARIO" == kyc-cards ]]; then
      "${compose[@]}" logs --tail 40 kyc-schema kyc-service kyc-worker cards-schema cards-service openbanking-service fraud-service disputes-temporal || true
    fi
  fi
  # Keep images across orchestrated scenarios; only drop volumes/containers.
  local -a down_args=(--volumes --remove-orphans)
  if [[ "${MICROSVC_KEEP_IMAGES:-0}" != 1 ]]; then
    down_args+=(--rmi local)
  fi
  if ! "${compose[@]}" down "${down_args[@]}"; then
    cleanup_passed=false
    if [[ "$status" == 0 ]]; then
      status=1
      stage=cleanup
    fi
  fi
  python3 - "$report" "$status" "$stage" "$cleanup_passed" "$browser_verdict" <<'REPORT'
import json
import sys
from pathlib import Path

path, status, stage, cleanup_passed, browser = sys.argv[1:]
path = Path(path)
report = json.loads(path.read_text()) if path.exists() else {"workflow_passed": False}
if report.get("scenario") in ("identity", "disputes"):
    report["browser_verdict"] = browser
report.update(command_passed=status == "0", command_stage=stage, cleanup_passed=cleanup_passed == "true")
path.write_text(json.dumps(report, indent=2) + "\n")
REPORT
  printf 'Scenario %s report %s\n' "$MICROSVC_SCENARIO" "$report"
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

docker info --format '{{.ServerVersion}}' >/dev/null
stage=startup
build_option=--no-build
if [[ "${MICROSVC_IMAGES_PREPARED:-0}" != 1 ]]; then
  pull_infrastructure_images
  build_option=--build
fi

# Clear partially created containers and volumes between startup attempts.
compose_up() {
  local attempt=1
  local up_args=(-d "$build_option")
  if [[ "${1:-}" == --no-deps ]]; then
    up_args+=(--no-deps)
    shift
  fi
  while (( attempt <= 5 )); do
    if "${compose[@]}" up "${up_args[@]}" "$@"; then
      return 0
    fi
    echo "Compose startup failed (attempt $attempt); retrying..." >&2
    "${compose[@]}" logs --tail 40 knowledge-service knowledge-schema rustfs || true
    "${compose[@]}" down --volumes --remove-orphans || true
    if (( attempt == 5 )); then
      return 1
    fi
    sleep $((attempt * 15))
    attempt=$((attempt + 1))
  done
}
if [[ "$MICROSVC_SCENARIO" == ai ]]; then
  # certs-init issues the frontend's mTLS client certificate into the volume subpath it mounts;
  # with --no-deps it must be listed explicitly or the frontend cannot start.
  compose_up --no-deps certs-init frontend ai-service provider-fixtures
elif [[ "$MICROSVC_SCENARIO" == disputes ]]; then
  compose_up frontend disputes-worker statement-worker notification-service
else
  # Temporal-backed services the scenario needs beyond the default stack.
  extra_services=()
  case "$MICROSVC_SCENARIO" in
    statement-jobs) extra_services=(statement-worker) ;;
    kyc-cards) extra_services=(kyc-service kyc-worker cards-service openbanking-service) ;;
  esac
  compose_up frontend notification-service ${extra_services[@]+"${extra_services[@]}"}
  export MICROSVC_GATEWAY="http://$("${compose[@]}" port api-gateway 8080)"
  export MICROSVC_NOTIFICATIONS="http://$("${compose[@]}" port notification-service 8080)"
  export MICROSVC_BROKER_CONTAINER="$("${compose[@]}" ps -q redpanda)"
  export MICROSVC_POSTGRES_CONTAINER="$("${compose[@]}" ps -q postgres)"
  export MICROSVC_MONGO_CONTAINER="$("${compose[@]}" ps -q mongodb)"
  export MICROSVC_FRAUD_CONTAINER="$("${compose[@]}" ps -q fraud-service)"
  export MICROSVC_TRANSACTIONS_CONTAINER="$("${compose[@]}" ps -q transactions-service)"
  export MICROSVC_CONSUMER_CONTAINER="$("${compose[@]}" ps -q notification-service)"
  if [[ "$MICROSVC_SCENARIO" == statement-jobs ]]; then
    export MICROSVC_STATEMENT_WORKER_CONTAINER="$("${compose[@]}" ps -q statement-worker)"
  fi
  if [[ "$MICROSVC_SCENARIO" == kyc-cards ]]; then
    export MICROSVC_KYC_WORKER_CONTAINER="$("${compose[@]}" ps -q kyc-worker)"
  fi
fi
export MICROSVC_FRONTEND="http://$("${compose[@]}" port frontend 3000)"
if [[ "$MICROSVC_SCENARIO" == disputes ]]; then
  stage=browser
  export MICROSVC_DISPUTES_PROJECT="$project"
  export MICROSVC_GATEWAY="http://$("${compose[@]}" port api-gateway 8080)"
  browser_verdict=failed
  (cd frontend && npm run test:e2e:real-backend -- --grep '(transfer dispute|statement export) survives' --workers=1)
  browser_verdict=passed
  stage=shared-journeys
  notifications="http://$("${compose[@]}" port notification-service 8080)"
  python3 tests/integration/kubernetes-smoke.py "$MICROSVC_FRONTEND" - "$notifications"
  # Read the workflows and cases the journeys left behind; the test merges its observations into the report.
  stage=temporal-evidence
  export MICROSVC_DISPUTES_TEMPORAL_CONTAINER="$("${compose[@]}" ps -q disputes-temporal)"
  export MICROSVC_POSTGRES_CONTAINER="$("${compose[@]}" ps -q postgres)"
  (cd "$suite" && go test -count=1 -timeout=4m -run '^TestDisputesTemporalEvidence$' -v .)
  # A skipped test would leave the initial failing report, so require the evidence to be present.
  python3 - "$report" <<'EVIDENCE'
import json
import sys

report = json.load(open(sys.argv[1]))
evidence = report.get("temporal_evidence") or {}
if not (report.get("workflow_passed") is True and evidence.get("dispute_workflows") and evidence.get("statement_workflows")):
    sys.exit("disputes report has no passing Temporal workflow evidence")
EVIDENCE
  stage=complete
  exit 0
fi
export MICROSVC_DELIVERIES="http://$("${compose[@]}" port provider-fixtures 8081)"
test_timeout=5m
if [[ -n "${TEMPORAL_TEST_UI_PORT:-}" ]]; then
  test_timeout=15m
fi
stage=workflow
(
  cd "$suite"
  go test -count=1 -timeout="$test_timeout" -run '^TestBankingIntegration$' -v .
  if [[ "$MICROSVC_SCENARIO" == ledger ]]; then
    go test -count=1 -timeout=3m -run '^TestVersionedMovements$' -v .
  fi
)
if [[ "$MICROSVC_SCENARIO" == ledger && "${MICROSVC_BROWSER:-0}" == 1 ]]; then
  stage=browser
  MICROSVC_MOVEMENTS=1 bash -c 'cd frontend && npm run test:e2e:real-backend -- movements.real-backend.spec.ts --workers=1'
fi
if [[ "$MICROSVC_SCENARIO" == identity && "${MICROSVC_BROWSER:-0}" == 1 ]]; then
  stage=browser
  browser_verdict=failed
  (cd frontend && npm run test:e2e:real-backend)
  browser_verdict=passed
fi
if [[ "$MICROSVC_SCENARIO" == kyc-cards ]]; then
  # This scenario has every schema the sample customers need, so it also checks that seed.
  stage=sample-customers
  "${compose[@]}" exec -T postgres psql -U postgres -d banking_app -v bsb= <database/seeds/sample-customers.sql
  python3 tests/integration/sample-customers.py "$MICROSVC_FRONTEND"
fi
stage=complete
