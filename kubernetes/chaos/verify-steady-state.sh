#!/usr/bin/env bash
# Checks the steady-state hypotheses documented in kubernetes/chaos/README.md after an
# experiment: ledger invariants in Postgres, outbox drained, and no SLO page firing.
#
# Usage: kubernetes/chaos/verify-steady-state.sh
# Environment:
#   NAMESPACE        banking-app
#   PROMETHEUS_URL   http://localhost:9090 (kubectl -n observability port-forward svc/prometheus 9090)
#                    Set to "skip" to check the database only.
#   PG_DEPLOYMENT    banking-postgres
set -euo pipefail

namespace="${NAMESPACE:-banking-app}"
pg="${PG_DEPLOYMENT:-banking-postgres}"
prometheus="${PROMETHEUS_URL:-http://localhost:9090}"
status=0

psql_value() {
  kubectl -n "$namespace" exec "deployment/$pg" -- psql -U postgres -d banking_app -At -c "$1"
}

expect_zero() {
  local description="$1" query="$2" value
  value="$(psql_value "$query")"
  if [[ "$value" == "0" ]]; then
    echo "ok    $description"
  else
    echo "FAIL  $description (found $value)"
    status=1
  fi
}

# A posted operation has exactly two legs that sum to zero. Deposits and withdrawals
# carry one leg, so only operations that touch two accounts are checked.
expect_zero "no operation posted twice to the same account" \
  "SELECT count(*) FROM (SELECT account_id, operation_id FROM accounts_service.account_postings GROUP BY 1,2 HAVING count(*) > 1) d"
expect_zero "every two-account operation balances to zero" \
  "SELECT count(*) FROM (SELECT operation_id FROM accounts_service.account_postings GROUP BY operation_id HAVING count(*) = 2 AND sum(amount) <> 0) d"
expect_zero "no transaction key applied twice" \
  "SELECT count(*) FROM (SELECT user_id, idempotency_key FROM transactions_service.transactions WHERE idempotency_key IS NOT NULL GROUP BY 1,2 HAVING count(*) > 1) d"
expect_zero "every balance equals its last posting" \
  "SELECT count(*) FROM accounts_service.accounts a JOIN LATERAL (SELECT balance_after FROM accounts_service.account_postings p WHERE p.account_id = a.id ORDER BY p.id DESC LIMIT 1) l ON true WHERE a.balance <> l.balance_after"

# The outbox is allowed to hold fresh rows (the relay runs continuously) but nothing
# older than two minutes and nothing quarantined.
expect_zero "outbox has no unpublished row older than 2 minutes" \
  "SELECT count(*) FROM transactions_service.event_outbox WHERE published_at IS NULL AND failed_at IS NULL AND created_at < now() - interval '2 minutes'"
expect_zero "outbox has no quarantined row" \
  "SELECT count(*) FROM transactions_service.event_outbox WHERE failed_at IS NOT NULL"

if [[ "$prometheus" != "skip" ]]; then
  firing="$(curl -fsS --get "$prometheus/api/v1/query" \
    --data-urlencode 'query=ALERTS{alertstate="firing", severity="page"}' |
    python3 -c 'import json,sys; r=json.load(sys.stdin)["data"]["result"]; print("\n".join(sorted({x["metric"]["alertname"] for x in r})))')"
  if [[ -z "$firing" ]]; then
    echo "ok    no page-severity SLO alert is firing"
  else
    echo "FAIL  page-severity alerts firing:"
    echo "$firing" | sed 's/^/        /'
    status=1
  fi
fi

exit "$status"
