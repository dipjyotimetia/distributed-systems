#!/usr/bin/env bash
# Static checks for the reliability assets (chaos, SLO rules, backup/DR, the k6 SLO scenario).
# Runs without a Docker daemon or a cluster. Optional tools (promtool, k6, kubectl,
# shellcheck) are used when present and reported as skipped otherwise.
set -euo pipefail

cd "$(dirname "$0")/../.."
status=0
fail() { echo "FAIL $*"; status=1; }
ok() { echo "ok   $*"; }
skip() { echo "skip $*"; }

# SLO rules are generated; a hand edit or a stale copy fails here.
if python3 scripts/slo/generate-rules.py --check; then ok "SLO rule files match the generator"; else fail "SLO rule files are stale"; fi
if python3 scripts/slo/validate-rules.py config/slo-rules.yml kubernetes/observability/slo-rules.yml; then
  ok "SLO rules are structurally valid"
else
  fail "SLO rules invalid"
fi
# (the generator --check above also covers both dashboard copies)
if cmp -s config/grafana/provisioning/dashboards/banking-slos.json kubernetes/observability/dashboards/banking-slos.json; then
  ok "Compose and Kubernetes SLO dashboards are identical"
else
  fail "banking-slos.json differs between config/grafana/provisioning/dashboards and kubernetes/observability/dashboards"
fi
python3 -c 'import json,sys; json.load(open("kubernetes/observability/dashboards/banking-slos.json"))' && ok "SLO dashboard is valid JSON"

if command -v promtool >/dev/null 2>&1; then
  promtool check rules config/slo-rules.yml kubernetes/observability/slo-rules.yml && ok "promtool check rules" || fail "promtool check rules"
else
  skip "promtool not installed"
fi

# YAML syntax of every manifest this work package owns.
python3 - <<'PY' && ok "YAML manifests parse" || fail "YAML manifests do not parse"
import glob, sys, yaml
files = (glob.glob("kubernetes/chaos/*.yaml") + glob.glob("kubernetes/backup/*.yaml")
         + ["docker-compose.chaos.yml", ".github/workflows/reliability.yml"])
for path in files:
    list(yaml.safe_load_all(open(path)))
PY
python3 -c 'import json; json.load(open("config/toxiproxy.json"))' && ok "toxiproxy.json is valid JSON"

if command -v kubectl >/dev/null 2>&1; then
  for dir in kubernetes/backup kubernetes/chaos kubernetes/observability; do
    kubectl kustomize "$dir" >/dev/null && ok "kustomize build $dir" || fail "kustomize build $dir"
  done
else
  skip "kubectl not installed"
fi

if bash scripts/dr/test-backup-retention.sh; then ok "backup retention logic"; else fail "backup retention logic"; fi

for script in tests/chaos/run.sh kubernetes/chaos/verify-steady-state.sh scripts/dr/restore-drill.sh kubernetes/backup/backup.sh; do
  bash -n "$script" && ok "bash -n $script" || fail "bash -n $script"
done
python3 -m py_compile tests/chaos/chaos_test.py scripts/slo/generate-rules.py scripts/slo/validate-rules.py && ok "python compiles"
find tests/chaos scripts/slo -name __pycache__ -prune -exec rm -rf {} +

# The workflow also inspects every scenario with the pinned image; a local k6 must run TypeScript.
if command -v k6 >/dev/null 2>&1; then
  k6 inspect tests/performance/k6/slo.ts >/dev/null && ok "k6 inspect slo.ts" || fail "k6 inspect slo.ts"
else
  skip "k6 not installed"
fi

exit "$status"
