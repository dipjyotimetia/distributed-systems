#!/usr/bin/env bash
# Restore drill: restores the latest Postgres backup into a scratch database and checks
# that the data is internally consistent. Run it on a schedule and before trusting a
# backup. See docs/disaster-recovery.md.
#
# Source of the dump (one of):
#   DUMP_FILE=/path/banking_app-<ts>.dump     use a local file (no S3 needed)
#   S3_ENDPOINT, S3_BUCKET + AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY
#                                              download the newest postgres/*.dump
#
# Target server (standard libpq variables): PGHOST, PGPORT, PGUSER, PGPASSWORD. The role
# must be allowed to CREATE and DROP DATABASE. Never point this at the production server
# unless that is deliberate: the scratch database is isolated but uses its resources.
#
# Optional MongoDB drill: set MONGO_DRILL_URI (a scratch MongoDB) and the newest
# mongodb/*.archive.gz is restored into the database drill_notifications.
#
# KEEP_SCRATCH=1 keeps the scratch database for inspection. Exit status is non-zero when
# any check fails. Needs: psql, pg_restore, sha256sum, and aws (S3 mode) / mongorestore.
set -euo pipefail

work="$(mktemp -d)"
scratch="restore_drill_$(date -u +%Y%m%d%H%M%S)_$$"
status=0
started="$(date +%s)"

cleanup() {
  if [[ "${KEEP_SCRATCH:-0}" != 1 ]]; then
    psql -X -q -d postgres -c "DROP DATABASE IF EXISTS \"$scratch\"" >/dev/null 2>&1 || true
  else
    echo "scratch database kept: $scratch"
  fi
  rm -rf "$work"
}
trap cleanup EXIT

pass() { echo "ok    $*"; }
fail() { echo "FAIL  $*"; status=1; }

s3() { aws --endpoint-url "${S3_ENDPOINT:?}" "$@"; }

latest_key() {
  # $1 key prefix, $2 suffix; newest object by LastModified
  s3 s3api list-objects-v2 --bucket "${S3_BUCKET:?}" --prefix "$1" \
    --query "sort_by(Contents[?ends_with(Key, \`$2\`)], &LastModified)[-1].Key" --output text
}

# ---- 1. Obtain the dump and verify its checksum -------------------------------------
if [[ -n "${DUMP_FILE:-}" ]]; then
  dump="$DUMP_FILE"
  sums="${DUMP_FILE%.dump}.sha256"
else
  key="$(latest_key postgres/banking_app- .dump)"
  [[ -n "$key" && "$key" != None ]] || { echo "no postgres dump found in s3://$S3_BUCKET/postgres/banking_app-*"; exit 1; }
  echo "latest dump: $key"
  dump="$work/$(basename "$key")"
  s3 s3 cp --only-show-errors "s3://$S3_BUCKET/$key" "$dump"
  sums="$work/$(basename "${key%.dump}").sha256"
  s3 s3 cp --only-show-errors "s3://$S3_BUCKET/${key%.dump}.sha256" "$sums" || true
fi
[[ -s "$dump" ]] || { echo "dump $dump is missing or empty"; exit 1; }

if [[ -f "$sums" ]]; then
  expected="$(awk -v f="$(basename "$dump")" '$2 == f {print $1}' "$sums")"
  actual="$(sha256sum "$dump" | awk '{print $1}')"
  if [[ -n "$expected" && "$expected" == "$actual" ]]; then pass "checksum matches the recorded sha256"; else fail "checksum mismatch or not recorded"; fi
else
  echo "warn  no .sha256 file next to the dump; skipping checksum verification"
fi

# ---- 2. Restore into a scratch database -----------------------------------------------
psql -X -q -d postgres -c "CREATE DATABASE \"$scratch\"" >/dev/null
# --no-owner/--no-privileges: the per-service roles do not need to exist on the drill
# server. Restoring them is part of a real recovery (globals-*.sql), not of this check.
if pg_restore --dbname "$scratch" --no-owner --no-privileges --exit-on-error "$dump"; then
  pass "pg_restore completed without errors"
else
  fail "pg_restore failed"
  exit 1
fi

q() { psql -X -At -d "$scratch" -c "$1"; }
expect_zero() {
  local description="$1" value
  value="$(q "$2")"
  if [[ "$value" == "0" ]]; then pass "$description"; else fail "$description (found $value)"; fi
}

# ---- 3. Structure and row counts -------------------------------------------------------
for table in accounts_service.accounts accounts_service.account_postings \
             transactions_service.transactions transactions_service.event_outbox; do
  if [[ "$(q "SELECT to_regclass('$table') IS NOT NULL")" == "t" ]]; then
    echo "info  $table: $(q "SELECT count(*) FROM $table") rows"
  else
    fail "$table is missing from the restored database"
  fi
done
if [[ "$(q "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'accounts_service' AND table_name = 'flyway_schema_history'")" == "1" ]]; then
  echo "info  accounts_service schema version: $(q "SELECT max(version::int) FROM accounts_service.flyway_schema_history WHERE success" 2>/dev/null || echo unknown)"
fi
for table in user_service.users public.users; do
  if [[ "$(q "SELECT to_regclass('$table') IS NOT NULL")" == "t" ]]; then
    echo "info  $table: $(q "SELECT count(*) FROM $table") rows"
  fi
done

# ---- 4. Balance-versus-postings consistency (the ledger) --------------------------------
# Accounts opened before posting coverage began have no postings, so only accounts that
# have at least one posting are compared.
expect_zero "every balance equals the balance_after of its newest posting" "
  SELECT count(*) FROM accounts_service.accounts a
  JOIN LATERAL (SELECT balance_after FROM accounts_service.account_postings p
                WHERE p.account_id = a.id ORDER BY p.id DESC LIMIT 1) last ON true
  WHERE a.balance <> last.balance_after"

expect_zero "each posting continues the running balance of its account" "
  SELECT count(*) FROM (
    SELECT balance_after, amount,
           lag(balance_after) OVER (PARTITION BY account_id ORDER BY id) AS previous
    FROM accounts_service.account_postings) t
  WHERE previous IS NOT NULL AND balance_after <> previous + amount"

expect_zero "no operation posted twice to the same account" "
  SELECT count(*) FROM (SELECT 1 FROM accounts_service.account_postings
                        GROUP BY account_id, operation_id HAVING count(*) > 1) d"

# Posting sources (MovementReservations.recordPosting callers): OPENING and
# MANUAL_ADJUSTMENT write one leg; MOVEMENT writes one leg (deposit, withdrawal) or two
# (transfer); OUTBOUND_PAYMENT writes one. Only a two-account operation can be checked
# for balance, and nothing may have more than two legs.
expect_zero "every two-leg operation sums to zero" "
  SELECT count(*) FROM (SELECT 1 FROM accounts_service.account_postings
                        WHERE source NOT IN ('OPENING', 'MANUAL_ADJUSTMENT', 'OUTBOUND_PAYMENT')
                        GROUP BY operation_id HAVING count(*) = 2 AND sum(amount) <> 0) d"

expect_zero "no operation has more than two legs" "
  SELECT count(*) FROM (SELECT 1 FROM accounts_service.account_postings
                        GROUP BY operation_id HAVING count(*) > 2) d"

expect_zero "no negative balance on a non-credit account" "
  SELECT count(*) FROM accounts_service.accounts WHERE balance < 0 AND account_type <> 'CREDIT'"

# ---- 5. Cross-service referential checks --------------------------------------------------
expect_zero "every posting belongs to an existing account" "
  SELECT count(*) FROM accounts_service.account_postings p
  LEFT JOIN accounts_service.accounts a ON a.id = p.account_id WHERE a.id IS NULL"

expect_zero "no transaction key applied twice for a customer" "
  SELECT count(*) FROM (SELECT 1 FROM transactions_service.transactions
                        WHERE idempotency_key IS NOT NULL
                        GROUP BY user_id, idempotency_key HAVING count(*) > 1) d"

# Transaction events reference transaction_id; movement lifecycle events have a NULL
# transaction_id and reference movement_id instead (exactly one of the two is set).
expect_zero "every transaction outbox row belongs to a transaction" "
  SELECT count(*) FROM transactions_service.event_outbox o
  LEFT JOIN transactions_service.transactions t ON t.id = o.transaction_id
  WHERE o.transaction_id IS NOT NULL AND t.id IS NULL"

expect_zero "every movement outbox row belongs to a movement" "
  SELECT count(*) FROM transactions_service.event_outbox o
  LEFT JOIN transactions_service.customer_movements m ON m.id = o.movement_id
  WHERE o.movement_id IS NOT NULL AND m.id IS NULL"

expect_zero "every outbox row references a transaction or a movement" "
  SELECT count(*) FROM transactions_service.event_outbox
  WHERE transaction_id IS NULL AND movement_id IS NULL"

expect_zero "no completed transfer references a missing account" "
  SELECT count(*) FROM transactions_service.transactions t
  WHERE t.status = 'COMPLETED' AND t.type = 'TRANSFER'
    AND (NOT EXISTS (SELECT 1 FROM accounts_service.accounts a WHERE a.id = t.from_account_id)
      OR NOT EXISTS (SELECT 1 FROM accounts_service.accounts a WHERE a.id = t.to_account_id))"

unpublished="$(q "SELECT count(*) FROM transactions_service.event_outbox WHERE published_at IS NULL AND failed_at IS NULL")"
echo "info  $unpublished outbox event(s) were unpublished at backup time; the relay sends them after a restore (consumers must tolerate duplicates)"

# ---- 6. Optional MongoDB drill -----------------------------------------------------------
if [[ -n "${MONGO_DRILL_URI:-}" && -z "${DUMP_FILE:-}" ]]; then
  mkey="$(latest_key mongodb/notifications- .archive.gz)"
  if [[ -n "$mkey" && "$mkey" != None ]]; then
    archive="$work/$(basename "$mkey")"
    s3 s3 cp --only-show-errors "s3://$S3_BUCKET/$mkey" "$archive"
    if mongorestore --uri "$MONGO_DRILL_URI" --gzip --archive="$archive" \
        --nsFrom 'notifications.*' --nsTo 'drill_notifications.*' --drop >/dev/null 2>&1; then
      pass "mongorestore of $mkey into drill_notifications"
    else
      fail "mongorestore failed"
    fi
  else
    fail "no mongodb archive found"
  fi
fi

elapsed=$(( $(date +%s) - started ))
echo "restore drill finished in ${elapsed}s (compare with the RTO in docs/disaster-recovery.md)"
if [[ $status -eq 0 ]]; then echo "RESULT: PASS"; else echo "RESULT: FAIL"; fi
exit "$status"
