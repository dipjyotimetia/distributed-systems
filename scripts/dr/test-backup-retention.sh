#!/usr/bin/env bash
# Exercises the retention logic of kubernetes/backup/backup.sh against a stub `aws` that
# serves canned S3 listings (the real JMESPath queries are evaluated by the AWS CLI and
# are not covered here). Timestamps are relative to today so the test does not rot.
#
#   case 1: five dumps, three old: the two oldest are pruned with their siblings, the
#           newest MIN_KEEP are kept even though one of them is old
#   case 2: MIN_KEEP or fewer dumps, all old: nothing is pruned
set -euo pipefail

cd "$(dirname "$0")/../.."
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin" "$work/backup/postgres"
touch "$work/backup/postgres/banking_app-20300101T000000Z.dump"

# Fix "now" once: recomputing it per call let a second boundary between building the
# listing and checking the log make the stamps differ (seen in CI as a false case 1 failure).
now="$(date -u +%s)"
day() { date -u -d "@$((now - $1 * 86400))" +%Y-%m-%dT%H:%M:%S+00:00; }
stamp() { date -u -d "@$((now - $1 * 86400))" +%Y%m%dT%H%M%SZ; }

cat >"$work/bin/aws" <<'STUB'
#!/bin/sh
shift 2
case "$1 $2" in
  "s3api head-bucket") exit 0 ;;
  "s3 cp") exit 0 ;;
  "s3api delete-object") echo "DELETE $*" >>"$STUB_LOG"; exit 0 ;;
  "s3api list-objects-v2")
    case "$*" in
      *sort_by*) cat "$STUB_LISTING" ;;
      *contains*)
        ts=$(echo "$*" | sed -n 's/.*contains(Key, `\([^`]*\)`.*/\1/p')
        printf 'postgres/banking_app-%s.dump\tpostgres/banking_app-%s.sha256\tpostgres/banking_app-globals-%s.sql\n' "$ts" "$ts" "$ts" ;;
    esac ;;
esac
STUB
chmod +x "$work/bin/aws"

# Rewrite the hard-coded /backup path so the script runs unprivileged.
sed "s#/backup#$work/backup#g" kubernetes/backup/backup.sh >"$work/backup.sh"

run() {
  : >"$STUB_LOG"
  PATH="$work/bin:$PATH" S3_ENDPOINT=http://stub S3_BUCKET=b RETENTION_DAYS=14 MIN_KEEP=3 \
    sh "$work/backup.sh" upload postgres >/dev/null
}
export STUB_LOG="$work/log" STUB_LISTING="$work/listing"
status=0

# Case 1: ages 400, 380 (old, prunable), 200 (old but within the newest 3), 2 and 1 (recent).
: >"$STUB_LISTING"
for age in 400 380 200 2 1; do
  printf 'postgres/banking_app-%s.dump\t%s\n' "$(stamp "$age")" "$(day "$age")" >>"$STUB_LISTING"
done
run
deleted="$(grep -c 'banking_app-.*\.dump' "$STUB_LOG" || true)"
if [[ "$deleted" == 2 ]] && grep -q "$(stamp 400)" "$STUB_LOG" && grep -q "$(stamp 380)" "$STUB_LOG" \
   && ! grep -q "$(stamp 200)" "$STUB_LOG" && grep -q "banking_app-$(stamp 400).sha256" "$STUB_LOG"; then
  echo "ok    prunes the two oldest dumps and their siblings, keeps the newest three"
else
  echo "FAIL  case 1: deleted $deleted dumps"; cat "$STUB_LOG"; status=1
fi

# Case 2: only MIN_KEEP dumps, every one of them old.
: >"$STUB_LISTING"
for age in 400 380 360; do
  printf 'postgres/banking_app-%s.dump\t%s\n' "$(stamp "$age")" "$(day "$age")" >>"$STUB_LISTING"
done
run
if [[ ! -s "$STUB_LOG" ]]; then
  echo "ok    prunes nothing when only MIN_KEEP dumps exist"
else
  echo "FAIL  case 2: pruned with only MIN_KEEP dumps"; cat "$STUB_LOG"; status=1
fi

# Case 3: fewer dumps than MIN_KEEP (the negative head count case).
: >"$STUB_LISTING"
printf 'postgres/banking_app-%s.dump\t%s\n' "$(stamp 400)" "$(day 400)" >>"$STUB_LISTING"
run
if [[ ! -s "$STUB_LOG" ]]; then
  echo "ok    prunes nothing when fewer than MIN_KEEP dumps exist"
else
  echo "FAIL  case 3: pruned the only dump"; cat "$STUB_LOG"; status=1
fi
exit "$status"
