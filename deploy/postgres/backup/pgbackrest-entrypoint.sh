#!/bin/bash
# Writes /etc/pgbackrest/pgbackrest.conf from the environment, then hands over to the stock postgres entrypoint.
# The repository is S3-compatible object storage in production (ELEPAY_BACKUP_REPO_TYPE=s3) and is always
# encrypted client-side with AES-256 using ELEPAY_BACKUP_CIPHER_PASS, so the storage provider never sees data.
set -euo pipefail
: "${ELEPAY_BACKUP_CIPHER_PASS:?set ELEPAY_BACKUP_CIPHER_PASS (32+ random characters, kept outside this host)}"
if [ "${#ELEPAY_BACKUP_CIPHER_PASS}" -lt 32 ]; then
  echo "ELEPAY_BACKUP_CIPHER_PASS must be at least 32 characters" >&2; exit 1
fi
repo_type="${ELEPAY_BACKUP_REPO_TYPE:-s3}"
mkdir -p /etc/pgbackrest
{
  echo "[global]"
  echo "repo1-type=${repo_type}"
  echo "repo1-cipher-type=aes-256-cbc"
  echo "repo1-cipher-pass=${ELEPAY_BACKUP_CIPHER_PASS}"
  echo "repo1-retention-full=${ELEPAY_BACKUP_RETENTION_FULL:-4}"
  echo "repo1-retention-diff=${ELEPAY_BACKUP_RETENTION_DIFF:-7}"
  echo "compress-type=zst"
  echo "process-max=${ELEPAY_BACKUP_PROCESSES:-2}"
  echo "log-level-console=info"
  echo "start-fast=y"
  # Synchronous archive-push on purpose. The async mode leaves a detached helper that, in a container where
  # PostgreSQL is process 1, PostgreSQL itself adopts; when that helper exits with an error (storage outage,
  # bad credentials) PostgreSQL treats it as a crashed child and restarts every connection. A synchronous
  # failure only fails the archive_command, which PostgreSQL retries while WAL waits safely in pg_wal.
  echo "spool-path=/var/lib/pgbackrest/spool"
  if [ "$repo_type" = "s3" ]; then
    : "${ELEPAY_BACKUP_S3_BUCKET:?set ELEPAY_BACKUP_S3_BUCKET}"
    : "${ELEPAY_BACKUP_S3_ENDPOINT:?set ELEPAY_BACKUP_S3_ENDPOINT}"
    : "${ELEPAY_BACKUP_S3_REGION:?set ELEPAY_BACKUP_S3_REGION}"
    : "${ELEPAY_BACKUP_S3_KEY:?set ELEPAY_BACKUP_S3_KEY}"
    : "${ELEPAY_BACKUP_S3_KEY_SECRET:?set ELEPAY_BACKUP_S3_KEY_SECRET}"
    echo "repo1-path=${ELEPAY_BACKUP_S3_PATH:-/elepay}"
    echo "repo1-s3-bucket=${ELEPAY_BACKUP_S3_BUCKET}"
    echo "repo1-s3-endpoint=${ELEPAY_BACKUP_S3_ENDPOINT}"
    echo "repo1-s3-region=${ELEPAY_BACKUP_S3_REGION}"
    echo "repo1-s3-key=${ELEPAY_BACKUP_S3_KEY}"
    echo "repo1-s3-key-secret=${ELEPAY_BACKUP_S3_KEY_SECRET}"
    echo "repo1-s3-uri-style=${ELEPAY_BACKUP_S3_URI_STYLE:-path}"
  else
    echo "repo1-path=${ELEPAY_BACKUP_REPO_PATH:-/var/lib/pgbackrest/repo}"
  fi
  echo
  echo "[elepay]"
  echo "pg1-path=${PGDATA:-/var/lib/postgresql/${PG_MAJOR:-18}/docker}"
  echo "pg1-user=${POSTGRES_USER:-postgres}"
} > /etc/pgbackrest/pgbackrest.conf
chown postgres:postgres /etc/pgbackrest/pgbackrest.conf
chmod 0600 /etc/pgbackrest/pgbackrest.conf
mkdir -p /var/lib/pgbackrest/spool && chown -R postgres:postgres /var/lib/pgbackrest
exec docker-entrypoint.sh "$@"
