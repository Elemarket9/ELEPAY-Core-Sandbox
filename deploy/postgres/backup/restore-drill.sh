#!/bin/bash
# Restore drill: restores the latest backup (or a point in time) into a THROWAWAY container, then proves the
# ledger is intact. It never touches the production database. Run monthly and after any backup change; it exits
# non-zero if the restore or any ledger check fails, so it can page someone.
#
#   ./restore-drill.sh                          latest state
#   ./restore-drill.sh "2026-12-21 14:30:00+00" state at that moment (point-in-time recovery)
#
# Needs the same ELEPAY_BACKUP_* variables as the postgres service, and the image built from deploy/postgres.
set -euo pipefail
target="${1:-}"
image="${ELEPAY_POSTGRES_IMAGE:-elepay-postgres:latest}"
name="elepay-restore-drill-$$"
data=$(mktemp -d)
cleanup() { if [ -n "${ELEPAY_DRILL_KEEP_LOGS:-}" ]; then docker logs "$name" 2>&1 | tail -40; fi; docker rm -f "$name" >/dev/null 2>&1 || true; rm -rf "$data"; }
trap cleanup EXIT
env_args=()
while IFS='=' read -r k _; do env_args+=(-e "$k"); done < <(env | grep '^ELEPAY_BACKUP_')
if [ -n "${PG_MAJOR:-}" ]; then env_args+=(-e "PG_MAJOR=${PG_MAJOR}"); fi
repo_mount=()
if [ "${ELEPAY_BACKUP_REPO_TYPE:-s3}" = "posix" ]; then
  repo_mount=(-v "${ELEPAY_BACKUP_REPO_HOST_DIR:?set ELEPAY_BACKUP_REPO_HOST_DIR for a posix repository}:/var/lib/pgbackrest/repo")
fi
restore_args=(--stanza=elepay --delta)
if [ -n "$target" ]; then restore_args+=(--type=time "--target=$target" --target-action=promote); fi

echo "Restoring into a throwaway container${target:+ at $target}…"
docker run --rm --init "${env_args[@]}" "${repo_mount[@]}" -v "$data:/var/lib/postgresql" -e POSTGRES_PASSWORD=drill \
  --entrypoint bash "$image" -c "
    /usr/local/bin/pgbackrest-entrypoint.sh true >/dev/null &&
    mkdir -p \"/var/lib/postgresql/\${PG_MAJOR:-18}/docker\" && chown -R postgres:postgres /var/lib/postgresql &&
    su postgres -c \"pgbackrest $(printf '%q ' "${restore_args[@]}") restore\""
docker run -d --init --name "$name" "${env_args[@]}" "${repo_mount[@]}" -v "$data:/var/lib/postgresql" -e POSTGRES_PASSWORD=drill \
  "$image" postgres -c archive_mode=off \
  -c max_connections="${ELEPAY_DRILL_MAX_CONNECTIONS:-1000}" -c max_worker_processes=64 -c max_wal_senders=20 \
  -c max_prepared_transactions="${ELEPAY_DRILL_MAX_PREPARED_TRANSACTIONS:-0}" -c max_locks_per_transaction=256 >/dev/null
# Recovery refuses to run if these limits are lower than on the primary; they are set generously on purpose.
for _ in $(seq 1 120); do
  if docker exec "$name" pg_isready -q 2>/dev/null && \
     [ "$(docker exec "$name" psql -U postgres -tAc 'select pg_is_in_recovery()' 2>/dev/null)" = "f" ]; then break; fi
  sleep 2
done
db="${ELEPAY_DB_NAME:-elepay}"
echo "Checking the restored ledger in database ${db}…"
docker exec -i "$name" psql -U postgres -d "$db" -v ON_ERROR_STOP=1 < "$(dirname "$0")/verify-ledger.sql"
echo "RESTORE DRILL PASSED"
