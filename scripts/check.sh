#!/usr/bin/env bash
# Fast, scoped pass/fail checks for the change on this branch.
#
# Runs only what the diff against origin/main touches: repo policy checks, then
# the unit tests of each changed service. Slow suites (Postgres/Temporal-backed
# tests, replay gate, contract drift, e2e) stay in CI.
#
# Used by the Stop hook (.claude/hooks/on-stop.sh) in cloud sessions, and by CI.
# Exits non-zero if any check fails, or if a toolchain a changed area needs is
# missing (a missing tool is reported, never counted as a pass).
#
#   scripts/check.sh               # checks for the current diff
#   CHECK_BASE=<ref> scripts/check.sh
#   CHECK_POLICY_ONLY=1 scripts/check.sh   # policy checks only (CI's policy-check job)
set -uo pipefail

root="$(git rev-parse --show-toplevel)"
cd "$root"

base_ref="${CHECK_BASE:-origin/main}"
if ! git rev-parse --verify -q "$base_ref" >/dev/null; then
  git fetch -q origin main 2>/dev/null || true
fi
if ! base="$(git merge-base "$base_ref" HEAD 2>/dev/null)"; then
  echo "check.sh: cannot find merge base with $base_ref (fetch origin main first)" >&2
  exit 1
fi

changed="$( {
  git diff --name-only "$base"...HEAD
  git diff --name-only HEAD
  git ls-files --others --exclude-standard
} | sort -u)"

failures=()
fail() { failures+=("$1"); echo "FAIL: $1"; }
pass() { echo "ok:   $1"; }
need() { command -v "$1" >/dev/null 2>&1 || { fail "$2: '$1' is not installed"; return 1; }; }
run() { # run <label> <cmd...>
  local label="$1"; shift
  echo "---- $label"
  if "$@"; then pass "$label"; else fail "$label"; fi
}

if [[ -z "$changed" ]]; then
  echo "check.sh: no changes against $base_ref"
  exit 0
fi

has() { grep -qE "$1" <<<"$changed"; }

# ---- Policy checks (AGENTS.md) -------------------------------------------

# CI owns these versions and image tags; concurrent branches would conflict.
for f in frontend/package.json simulation-client/package.json; do
  if git diff "$base" -- "$f" | grep -qE '^[-+][[:space:]]*"version"'; then
    fail "policy: $f version is CI-owned (synced from VERSION)"
  fi
done
if git diff "$base" -- 'kubernetes/base/deployments/*.yaml' | grep -qE '^[-+][[:space:]]*image:'; then
  fail "policy: image tags in kubernetes/base/deployments are CI-owned"
fi

# Java services need a serviceVersion bump when their shipped code changes
# (src/main; a test-only change ships nothing new).
for svc in accounts-service transactions-service api-gateway payments-service; do
  if has "^backend/$svc/src/main/"; then
    if git diff "$base" -- "backend/$svc/gradle.properties" | grep -qE '^\+serviceVersion='; then
      pass "policy: $svc serviceVersion bumped"
    else
      fail "policy: backend/$svc changed but serviceVersion in backend/$svc/gradle.properties is not bumped"
    fi
  fi
done

# Generated code changes only alongside a contract or generator change.
if has '(^|/)(gen|generated)/|^frontend/src/gen/' && ! has '^contracts/|^scripts/'; then
  fail "policy: generated code changed without a contracts/ or scripts/ change (regenerate, don't hand-edit)"
fi

# ---- Per-area checks ------------------------------------------------------

if [[ "${CHECK_POLICY_ONLY:-}" != 1 ]]; then

for svc in fraud-service kyc-service cards-service disputes-service notification-service openbanking-service; do
  has "^backend/$svc/" || continue
  need go "$svc" || continue
  dir="backend/$svc"
  unformatted="$(cd "$dir" && find . -name '*.go' -not -path '*/gen/*' -not -path '*/generated/*' -not -name '*_gen.go' -not -name '*.gen.go' -print0 | xargs -0 -r gofmt -l)"
  if [[ -n "$unformatted" ]]; then fail "$svc: gofmt needed: $unformatted"; else pass "$svc: gofmt"; fi
  (cd "$dir" && go mod download >/dev/null 2>&1)  # keep download noise out of the log
  run "$svc: go vet" bash -c "cd '$dir' && go vet ./..."
  run "$svc: go test" bash -c "cd '$dir' && go test ./..."
done

for svc in accounts-service transactions-service api-gateway payments-service; do
  has "^backend/$svc/" || continue
  if ! java -version 2>&1 | grep -qE 'version "(2[5-9]|[3-9][0-9])'; then
    fail "$svc: JDK 25+ is not installed (Gradle toolchain needs it)"
    continue
  fi
  run "$svc: gradle test" ./gradlew -q ":$svc:test"
done

if has '^backend/ai-service/'; then
  need uv ai-service && run "ai-service: pytest" bash -c 'cd backend/ai-service && uv run pytest -q'
fi
if has '^backend/knowledge-service/'; then
  need uv knowledge-service && run "knowledge-service: pytest" bash -c \
    'cd backend/knowledge-service && KNOWLEDGE_STORE=memory STORAGE_BACKEND=local uv run pytest -q'
fi

if has '^backend/user-service(-tests)?/'; then
  need dotnet user-service && {
    run "user-service: build" dotnet build -v q backend/user-service
    run "user-service: test" dotnet test -v q backend/user-service-tests
  }
fi

if has '^frontend/'; then
  if need npm frontend; then
    if [[ ! -d frontend/node_modules ]]; then
      run "frontend: npm ci" bash -c 'cd frontend && npm ci --no-audit --no-fund --loglevel=error'
    fi
    run "frontend: lint" bash -c 'cd frontend && npm run -s lint'
    run "frontend: format" bash -c 'cd frontend && npm run -s format:check'
    run "frontend: test" bash -c 'cd frontend && npm test --silent'
  fi
fi

if has '^contracts/openapi/transactions\.yaml$'; then
  need python3 contracts && run "contracts: movement contract" python3 scripts/check-movement-contract.py
fi

if has '^kubernetes/overlays/'; then
  if need kubectl kubernetes; then
    for overlay in $(grep -oE '^kubernetes/overlays/[^/]+' <<<"$changed" | sort -u); do
      [[ -f "$overlay/kustomization.yaml" ]] || continue
      run "kustomize: $overlay" bash -c "kubectl kustomize '$overlay' >/dev/null"
    done
  fi
fi

if has '^\.claude/hooks/'; then
  for h in .claude/hooks/*.sh; do run "hook syntax: $h" bash -n "$h"; done
fi
run "settings.json parses" bash -c 'jq -e . .claude/settings.json >/dev/null'

fi

echo
echo "Left to CI: Postgres/Temporal-backed tests, replay gate, contract drift, e2e."
if ((${#failures[@]})); then
  echo "check.sh: ${#failures[@]} check(s) failed:"
  printf '  - %s\n' "${failures[@]}"
  exit 1
fi
echo "check.sh: all checks passed"
