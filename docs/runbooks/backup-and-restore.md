# Backup and restore

The ledger, balances and audit trail live in one PostgreSQL database. Losing it would mean losing what every
merchant and customer is owed, so it is backed up continuously, off this host, encrypted, and restored for
real every month.

| | Target |
|---|---|
| Recovery point (data you can lose) | about 1 minute (WAL is pushed at least every 60 s, `archive_timeout`) |
| Recovery time (to a working database) | under 2 hours for a full rebuild on a new host |
| Retention | 4 weekly full backups, 7 daily differentials, and all WAL between them: any second of the last 4 weeks |
| Proof | monthly restore drill (`deploy/postgres/backup/restore-drill.sh`), which must print `RESTORE DRILL PASSED` |

## How it works

- `deploy/postgres/Dockerfile` adds **pgBackRest** to PostgreSQL 18. PostgreSQL hands every finished WAL file to
  `pgbackrest archive-push`, which compresses it, **encrypts it with AES-256 on this host**, and uploads it to
  S3-compatible object storage.
- Archiving is **synchronous** and the container runs with an init process (`init: true`). If storage is down,
  PostgreSQL keeps the WAL in `pg_wal` and retries; it never restarts. (The asynchronous mode was tested and
  rejected: when a push failed, PostgreSQL treated pgBackRest's background helper as a crashed child and
  restarted every connection.)
- `deploy/postgres/backup/backup.sh` takes the base backups: `full` weekly and `diff` daily. A restore combines
  the last full backup, the latest differential and the WAL after it, up to any chosen second.
- The app publishes `elepay_backup_archiving_enabled`, `elepay_backup_last_archived_age_seconds` and
  `elepay_backup_wal_archive_failures`. `deploy/monitoring/financial-alerts.yml` pages when archiving is off,
  stale for 10 minutes, or failing.

## One-time setup

1. **Storage.** Create a bucket with a different provider or region from the database host, so one incident
   can't take both. Turn on bucket versioning and, if offered, object lock (write once, read many) for at least
   35 days, so a stolen key can't delete backups. Create an access key that can only read and write that bucket.
2. **Encryption passphrase.** Generate one (`openssl rand -base64 48`). Store it in the company password manager
   **and** offline with the main administrator. Without it no backup can ever be read, by anyone, including us.
3. **Environment** (`.env` next to `deploy/docker-compose.prod.yml`): `ELEPAY_BACKUP_CIPHER_PASS`,
   `ELEPAY_BACKUP_S3_BUCKET`, `ELEPAY_BACKUP_S3_ENDPOINT` (for example `s3.eu-west-1.amazonaws.com`),
   `ELEPAY_BACKUP_S3_REGION`, `ELEPAY_BACKUP_S3_KEY`, `ELEPAY_BACKUP_S3_KEY_SECRET`, and optionally
   `ELEPAY_BACKUP_S3_PATH` (default `/elepay`).
4. **Firewall.** The postgres container has a `backup_egress` network for uploads only. Run
   `BACKUP_EGRESS_CIDRS="<the storage endpoint's address ranges>" deploy/firewall/docker-user-iptables.sh`,
   so it can reach nothing else.
5. **First backup.** `docker compose -f deploy/docker-compose.prod.yml up -d --build postgres`, then
   `deploy/postgres/backup/backup.sh full`. The script creates the backup stanza, checks that WAL reaches the
   bucket, and prints `pgbackrest info`.
6. **Schedule** (root crontab on the database host):
   ```cron
   30 1 * * 0    /opt/elepay/deploy/postgres/backup/backup.sh full >> /var/log/elepay-backup.log 2>&1
   30 1 * * 1-6  /opt/elepay/deploy/postgres/backup/backup.sh diff >> /var/log/elepay-backup.log 2>&1
   ```
7. **First drill.** Run the restore drill (below) the same day. A backup is only proven once it has been restored.

Existing deployment: the image change needs one PostgreSQL restart (`up -d --build postgres`) in a maintenance
window. Archiving starts with it.

## Monthly restore drill

On any host with Docker and the `.env` above (not the production database host, if possible):

```bash
docker compose -f deploy/docker-compose.prod.yml build postgres
ELEPAY_DB_NAME=<prod database name> deploy/postgres/backup/restore-drill.sh
```

It restores into a throwaway container and runs `verify-ledger.sql`, which checks that:

- every transaction balances in every currency;
- every account balance equals the sum of its journal entries;
- no migration failed;
- no customer or merchant balance is below zero;
- every paid checkout has its payment posting, the right total, and lines that add up to its subtotal;
- no checkout line is refunded, disputed or settled beyond its amount, and each line's refunded total matches its
  refunds (a failed rail refund still counts: the money waits in refunds-in-flight);
- every payout that left was reserved first and has its completion posting;
- every dispute held the money, and every decided dispute posted its outcome.

`LEDGER OK` covers the first three checks and `RECORDS OK` covers the rest; a failure lists every check that failed.

It also reports counts and the latest posting time. It exits non-zero on any failure. Record the date, the
latest posting time and the result in the ops log. Point-in-time drill: add a timestamp, for example
`restore-drill.sh "2026-12-21 14:30:00+00"`.

## Restoring for real

**Stop the app first** (`docker compose stop elepay`) so nothing writes during the restore. Decide what you're
restoring:

**A. The host or disk is lost.** Build a new host from the deploy runbook with the same `.env`, but **don't
start `elepay`**. Then:

```bash
docker compose -f deploy/docker-compose.prod.yml up -d --no-start postgres
docker compose -f deploy/docker-compose.prod.yml run --rm --user postgres --entrypoint bash postgres -c \
  "/usr/local/bin/pgbackrest-entrypoint.sh true && pgbackrest --stanza=elepay --delta restore"
docker compose -f deploy/docker-compose.prod.yml up -d postgres
```

**B. Bad data was written** (an operator error, a bad migration). Restore to just before it, for example
`--type=time "--target=2026-12-21 14:29:00+00" --target-action=promote`. **Everything after that second is
discarded**, so write down what happened after it first.

Then, every time:

1. Check that the restored server allows at least as many connections, worker processes and locks as before.
   Recovery refuses to start otherwise (`recovery aborted because of insufficient parameter settings`).
2. Run `verify-ledger.sql` against the restored database. **Don't start the app until it prints `LEDGER OK`.**
3. Start the app with every money module paused (Ops → kill switches), then reconcile with every partner (rails,
   banks, mobile money) for the period from the restore point to now. Money that moved at a partner after the
   restore point is **not** in the restored ledger. Use `docs/runbooks/rail-recovery.md` and
   `docs/runbooks/reconciliation.md` to bring each one in, and resume modules one at a time.
4. Take a new full backup (`backup.sh full`): the restore started a new timeline.
5. Write the incident up: cause, restore point, data re-entered, and time to recover.

## When an alert fires

- **`ElepayBackupArchiveStale` / `ElepayBackupArchiveFailing`:** check `docker compose logs postgres | grep -i pgbackrest`,
  then the bucket's credentials, quota and reachability (firewall `BACKUP_EGRESS_CIDRS`). WAL queues locally in
  the `pgbackrest_spool` volume and on disk in `pg_wal` until the push works again, so fix it before the disk fills.
  Then run `pgbackrest --stanza=elepay check`.
- **`ElepayBackupArchivingOff`:** the postgres service is running without the backup settings. Redeploy it from
  `deploy/docker-compose.prod.yml`.
