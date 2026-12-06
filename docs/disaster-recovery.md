# Disaster recovery

What is backed up, how often, how to restore it, and how to prove the backup works.
Related: [money-movement-recovery.md](money-movement-recovery.md) covers the
coordinated-snapshot gate (`make test-integration-payments`) and ledger reconciliation;
this page covers the scheduled backups and the restore drill.

## Targets

RPO is how much data can be lost, RTO how long recovery may take. The "now" column is
what the assets in this repository deliver today; the "target" column is what a
production deployment should reach and needs extra work (marked).

| Data | RPO now | RPO target | RTO target | Backed up by |
|---|---|---|---|---|
| Postgres `banking_app` (users, accounts, ledger, transactions, outbox, per-service schemas) | 24 h (nightly logical dump) | 15 min, needs continuous WAL archiving (not implemented) | 1 h | `kubernetes/backup`, nightly 02:17 UTC |
| Temporal state (Kubernetes full overlay: databases `temporal`, `temporal_visibility` in the same Postgres) | 24 h | 15 min with WAL archiving | 1 h | same job, when the databases exist |
| MongoDB `notifications` (events, delivery state, quarantine) | 24 h, only where `kubernetes/backup` is applied (see note) | 24 h (rebuildable from Kafka within its retention) | 1 h | `kubernetes/backup`, nightly 02:37 UTC |
| Kafka / Redpanda topics | not backed up (on a PVC since this change, so a pod restart no longer loses them) | none: the transactional outbox is the source of truth | 30 min to replay | see "Kafka replay" |
| Statement exports, knowledge-service document blobs | not backed up | statements are regenerable; blobs need their own backup | n/a | gap, see below |

The worst case for the ledger today is losing up to 24 hours of postings. The 15-minute
target is a design goal, not a claim.

**MongoDB, what the 24 h actually depends on.** Until this change the base MongoDB
Deployment had no volume, so every pod restart (node drain, OOM, rollout) emptied the
`notifications` database: the effective RPO was "since the pod last started", and a restored
dump was lost again at the next restart. The base now mounts the `banking-mongodb-data` PVC
(Redpanda likewise mounts `banking-kafka-data`). The 24 h figure still holds only when
`kubernetes/backup` is applied, which no overlay or Argo application does by default, and
Compose has no MongoDB backup at all (only the `mongodb_data` volume). Without the backup
job, losing the volume loses notification history back to what the outbox can replay
(`TRANSACTIONS_OUTBOX_RETENTION_DAYS`, see "Kafka replay").

RTO is measured, not assumed: the restore drill prints its elapsed time. Run it with
production-sized data and compare with the target. A dump restore takes time roughly
proportional to data size, so the 1 h target stops being realistic past a few tens of GB
of Postgres, at which point move to physical backups with PITR.

## What the backup does

`kubectl apply -k kubernetes/backup` creates two CronJobs in `banking-app`:

- `banking-postgres-backup`: an init container runs `pg_dump --format=custom` for
  `banking_app` (and `temporal` / `temporal_visibility` if present) and
  `pg_dumpall --globals-only` for the roles, validates each archive with
  `pg_restore --list`, and writes SHA-256 sums. The main container uploads to S3 and
  applies retention. The globals file contains role password hashes, so the backup
  bucket must be private, encrypted at rest, and readable only by the backup and
  restore identities.
- `banking-mongodb-backup`: `mongodump --gzip --archive` of the `notifications`
  database, same upload step.

Objects land in `s3://<S3_BUCKET>/postgres/` and `/mongodb/` as
`<family>-<UTC timestamp>.dump|archive.gz` plus a `.sha256`. Retention (`RETENTION_DAYS`,
default 14) deletes older dumps with their sibling files, but `MIN_KEEP` (default 3) of
each family is always kept so a long outage of the job cannot delete the last good dump.

Configuration is in `kubernetes/backup/config.yaml`: `S3_ENDPOINT` and `S3_BUCKET` in a
ConfigMap. The base deployment has no object store, so the endpoint is a placeholder until
you point it at RustFS, MinIO or S3. The credentials are **not** in the kustomization:
create the Secret before applying it, from a file or your secret manager, never from a
committed manifest:

```bash
kubectl -n banking-app create secret generic banking-backup-s3 \
  --from-literal=AWS_ACCESS_KEY_ID=... --from-literal=AWS_SECRET_ACCESS_KEY=...
```

(For the local RustFS from `docker-compose.yml` the development keys are `rustfsadmin`.)
The pods run as non-root with all capabilities dropped. The Postgres step currently uses
the `postgres` superuser from `banking-postgres-secret`; a dedicated role with
`pg_read_all_data` (and `CONNECT` on each database) is enough for `pg_dump` and is the
recommended production setup, but `pg_dumpall --globals-only` still needs a role that can
read `pg_authid`, so keep roles in your infrastructure code if you drop superuser. The pods opt out of Istio injection, otherwise the sidecar
keeps the Job pod alive forever.

In Docker Compose there is no scheduled job; take a dump by hand with
`docker compose exec postgres pg_dump -U postgres --format=custom banking_app > banking_app.dump`
and feed it to the drill with `DUMP_FILE`.

## Restore drill

`scripts/dr/restore-drill.sh` (`make dr-restore-drill`) restores the newest
`postgres/banking_app-*.dump` into a scratch database on a Postgres server you point it
at, runs integrity checks, and drops the scratch database. Run it weekly and after any
schema migration.

```bash
# From S3
export S3_ENDPOINT=http://localhost:9000 S3_BUCKET=banking-backups \
       AWS_ACCESS_KEY_ID=rustfsadmin AWS_SECRET_ACCESS_KEY=rustfsadmin
export PGHOST=localhost PGUSER=postgres PGPASSWORD=password
make dr-restore-drill

# From a local file, no S3
DUMP_FILE=./banking_app-20260101T021700Z.dump make dr-restore-drill

# Also restore the newest MongoDB archive into a scratch MongoDB
MONGO_DRILL_URI=mongodb://localhost:27017 make dr-restore-drill
```

Checks (any failure exits non-zero and prints `RESULT: FAIL`):

- the SHA-256 recorded at backup time matches the downloaded file
- `pg_restore` completes with no errors
- the accounts, postings, transactions and outbox tables exist; row counts are printed
- **balance versus postings:** every account's balance equals the `balance_after` of its
  newest posting; each posting continues its account's running balance
  (`balance_after = previous balance_after + amount`); no operation is posted twice to an
  account; every two-leg operation sums to zero; no non-credit account is negative
- **cross-service references:** every posting belongs to an account; no transaction key
  is used twice for a customer; every outbox row belongs to a transaction; no completed
  transfer points at a missing account

The drill crosses schema boundaries on purpose: it is operator tooling over a backup, not
a service, and the cross-schema checks are the point. Accounts that predate the posting
journal have no postings and are skipped by the balance checks (`postingCoverageStart`
in [money-movement-recovery.md](money-movement-recovery.md)).

The drill restores with `--no-owner --no-privileges`, so it does not test role
restoration. A real recovery restores `banking_app-globals-<ts>.sql` first.

## Recovery procedure

1. **Declare and contain.** Stop writers (`kubectl -n banking-app scale deploy
   banking-gateway banking-transactions banking-accounts --replicas=0`) so no new
   postings land on a half-restored ledger.
2. **Provision Postgres** (new PVC or instance), then restore roles and data from the
   same backup timestamp:
   `psql -f banking_app-globals-<ts>.sql`, `createdb banking_app`,
   `pg_restore --dbname banking_app --exit-on-error banking_app-<ts>.dump`.
   For Temporal, restore `temporal-<ts>.dump` and `temporal_visibility-<ts>.dump` from
   the same timestamp.
3. **Run the integrity checks** with `DUMP_FILE` pointing at the file you restored, or
   rerun the SQL in `scripts/dr/restore-drill.sh` against the real database. Do not
   resume writes on a failing check.
4. **MongoDB:** `mongorestore --gzip --archive=notifications-<ts>.archive.gz`.
5. **Restore compatible readers and workers first**, then writers. Verify held amounts,
   ledger postings, outstanding decisions and event IDs before resuming (see
   [money-movement-recovery.md](money-movement-recovery.md)).
6. **Reconcile the gap.** Anything between the backup time and the failure is lost
   (RPO). Customers retrying with the same `Idempotency-Key` are safe: a key that was
   lost is applied once on retry, a key that survived returns the original result.
7. **Replay events** (below), then record the incident and the measured RTO.

## Temporal

Temporal's persistence is the source of truth for in-flight workflows. In the Compose
stack it is a dev server with a SQLite file on the `disputes_temporal_data` volume, which
nothing backs up; losing it loses running workflow histories (disputes escalations,
statement exports in flight) but not the banking data. In the Kubernetes full overlay
Temporal uses the `temporal` and `temporal_visibility` databases on the banking Postgres
instance, and `backup.sh` dumps them when they exist.

Consistency: the repository's pattern stores database state and the workflow start
together, and workflows carry IDs and reload state through activities. After restoring
Temporal and the business databases from different points in time, a workflow can refer
to a row that no longer exists, or a row can have no workflow. Restore both from the same
backup window, and after the restore list open workflows
(`temporal workflow list --query 'ExecutionStatus="Running"'`) and terminate or reset any
whose business record is missing. Dumps taken seconds apart by separate `pg_dump` calls
are not a mutually consistent snapshot; for exact consistency quiesce writers first or use
a storage-level snapshot of the volume.

## Kafka replay

Topics are not backed up. The Redpanda broker in this repository is a single node and
holds events that are derived data: `transaction-events` and `movement-lifecycle-v1` are
written from `transactions_service.event_outbox`, which is inside the Postgres backup.

- **Broker lost, Postgres intact:** recreate the topics (the Redpanda health check in
  `docker-compose.yml` shows the commands) and the Avro schemas from `contracts/avro/`,
  then let the relay publish. Unpublished rows go out by themselves in id order.
- **Consumers need events again** (for example notification-service lost its MongoDB and
  was restored from an old backup): make the relay republish a window of rows, after
  checking the retention below.

  ```sql
  -- Re-publish transaction events from outbox id 1000 onwards. At-least-once delivery:
  -- consumers deduplicate by eventId (event_key).
  UPDATE transactions_service.event_outbox
     SET published_at = NULL, claimed_until = NULL, claim_token = NULL,
         publish_attempts = 0, failed_at = NULL, last_error = NULL
   WHERE id >= 1000;
  ```

- **Retention bounds replay.** Published outbox rows are pruned after
  `TRANSACTIONS_OUTBOX_RETENTION_DAYS` (default 14). Events older than that cannot be
  replayed from the database; take that into account if you raise the MongoDB backup
  interval or lengthen the RPO.
- **After a Postgres restore,** events published after the backup was taken are in Kafka
  but their outbox rows show as unpublished again, so they are published a second time.
  This is expected; the drill prints how many rows were unpublished at backup time.

## Not covered (gaps)

- Continuous WAL archiving and point-in-time recovery, needed to reach a minutes-level RPO.
- Object storage: statement exports (regenerable) and the knowledge-service document
  blobs on its PVC and RustFS bucket have no backup job here.
- Redis (rate-limit counters, ephemeral) and the Redpanda Schema Registry topic.
- A scheduled in-cluster drill. `scripts/dr/restore-drill.sh` runs from any machine with
  `psql`, `pg_restore` and the AWS CLI; wiring it as a weekly CronJob needs a scratch
  Postgres in the cluster and is not done.
- The CronJobs and the S3 retention logic have been exercised only with local fixtures
  (a local Postgres 16 and a stubbed `aws`), not against a cluster or a real object store.
