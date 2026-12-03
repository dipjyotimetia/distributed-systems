#!/bin/sh
# Backup steps for the CronJobs in this directory. Each CronJob pod runs a dump step in
# an init container (which has the database client) and `upload` in the main container
# (which has the AWS CLI), sharing an emptyDir at /backup.
#
#   backup.sh dump-postgres   pg_dump of the banking database, plus the Temporal
#                             databases when they exist (full overlay), plus the roles
#   backup.sh dump-mongodb    mongodump of the notification-service database
#   backup.sh upload <prefix> copy /backup/<prefix>/* to S3 and apply retention
#
# Object layout: <prefix>/<family>-<UTC timestamp>.<dump|archive.gz>, with a
# <family>-<timestamp>.sha256 next to it. Families: banking_app, temporal,
# temporal_visibility, notifications. The roles file banking_app-globals-<ts>.sql belongs
# to the banking_app family.
#
# Environment (from the banking-backup-config ConfigMap and banking-backup-s3 Secret):
#   S3_ENDPOINT, S3_BUCKET, AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY, AWS_DEFAULT_REGION
#   RETENTION_DAYS (default 14), MIN_KEEP (default 3): the newest MIN_KEEP dumps of a
#   family are never pruned, so a long outage of the backup job cannot delete the last
#   good dump.
set -eu

stamp="$(date -u +%Y%m%dT%H%M%SZ)"

dump_database() {
  # $1 database name. Custom format: compressed, and pg_restore can restore single
  # schemas or tables. The archive is listed straight away so an unreadable dump fails
  # the job now and not at restore time.
  PGDATABASE="$1" pg_dump --format=custom --no-password --file "/backup/postgres/$1-$stamp.dump"
  pg_restore --list "/backup/postgres/$1-$stamp.dump" >/dev/null
}

case "${1:-}" in
  dump-postgres)
    mkdir -p /backup/postgres
    : "${PGHOST:?}" "${PGUSER:?}" "${PGPASSWORD:?}" "${PGDATABASE:?}"
    dump_database "$PGDATABASE"
    # Roles are cluster-wide and not part of a database dump; a restore needs the
    # per-service roles (accounts_service_user, ...) to exist.
    pg_dumpall --globals-only --no-password --file "/backup/postgres/$PGDATABASE-globals-$stamp.sql"
    (cd /backup/postgres && sha256sum "$PGDATABASE-$stamp.dump" "$PGDATABASE-globals-$stamp.sql" >"$PGDATABASE-$stamp.sha256")
    # Temporal keeps workflow state in its own databases on the same server (full overlay).
    for db in temporal temporal_visibility; do
      if [ "$(psql -d postgres --no-password -Atc "SELECT count(*) FROM pg_database WHERE datname = '$db'")" = 1 ]; then
        dump_database "$db"
        (cd /backup/postgres && sha256sum "$db-$stamp.dump" >"$db-$stamp.sha256")
      fi
    done
    ls -l /backup/postgres
    ;;
  dump-mongodb)
    mkdir -p /backup/mongodb
    : "${MONGO_URI:?}"
    mongodump --uri "$MONGO_URI" --db notifications --gzip --archive="/backup/mongodb/notifications-$stamp.archive.gz"
    (cd /backup/mongodb && sha256sum "notifications-$stamp.archive.gz" >"notifications-$stamp.sha256")
    ls -l /backup/mongodb
    ;;
  upload)
    prefix="${2:?usage: backup.sh upload <postgres|mongodb>}"
    : "${S3_ENDPOINT:?}" "${S3_BUCKET:?}"
    s3() { aws --endpoint-url "$S3_ENDPOINT" "$@"; }
    s3 s3api head-bucket --bucket "$S3_BUCKET" 2>/dev/null || s3 s3api create-bucket --bucket "$S3_BUCKET"
    for file in /backup/"$prefix"/*; do
      s3 s3 cp --only-show-errors "$file" "s3://$S3_BUCKET/$prefix/$(basename "$file")"
    done
    echo "uploaded $prefix backup $stamp"

    # Retention, per family: drop dumps older than RETENTION_DAYS, together with the
    # files that share their timestamp, but keep the newest MIN_KEEP dumps.
    retention="${RETENTION_DAYS:-14}"
    min_keep="${MIN_KEEP:-3}"
    cutoff="$(date -u -d "-$retention days" +%s)"
    for file in /backup/"$prefix"/*.dump /backup/"$prefix"/*.archive.gz; do
      [ -e "$file" ] || continue
      name="$(basename "$file")"; name="${name%.dump}"; name="${name%.archive.gz}"
      family="${name%-*}"
      dumps="$(s3 s3api list-objects-v2 --bucket "$S3_BUCKET" --prefix "$prefix/$family-" \
        --query 'sort_by(Contents,&LastModified)[?ends_with(Key, `.dump`) || ends_with(Key, `.archive.gz`)].[Key,LastModified]' \
        --output text | grep -v '^None$' || true)"
      total="$(printf '%s\n' "$dumps" | grep -c . || true)"
      # Never prune when MIN_KEEP or fewer dumps exist (a negative `head -n` count would
      # otherwise be read as "all but the last N").
      [ "$total" -gt "$min_keep" ] || continue
      printf '%s\n' "$dumps" | head -n "$((total - min_keep))" | while read -r key modified; do
        [ -n "$key" ] || continue
        [ "$(date -u -d "$modified" +%s)" -lt "$cutoff" ] || continue
        old="${key##*/}"; old="${old%.dump}"; old="${old%.archive.gz}"
        timestamp="${old##*-}"
        echo "pruning $key (modified $modified)"
        for sibling in $(s3 s3api list-objects-v2 --bucket "$S3_BUCKET" --prefix "$prefix/$family-" \
            --query "Contents[?contains(Key, \`$timestamp\`)].Key" --output text); do
          s3 s3api delete-object --bucket "$S3_BUCKET" --key "$sibling" >/dev/null
        done
      done
    done
    ;;
  *)
    echo "usage: backup.sh dump-postgres | dump-mongodb | upload <postgres|mongodb>" >&2
    exit 2
    ;;
esac
