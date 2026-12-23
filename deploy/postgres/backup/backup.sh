#!/bin/bash
# Takes an ELEPAY database backup with pgBackRest inside the running postgres container.
#   ./backup.sh full   weekly (Sunday 01:30)      ./backup.sh diff   daily (01:30 other days)
# WAL is archived continuously in between, so any second can be restored (point-in-time recovery).
# The first run creates the backup "stanza" and checks that WAL archiving reaches the repository.
set -euo pipefail
type="${1:-diff}"
case "$type" in full|diff|incr) ;; *) echo "usage: $0 full|diff|incr" >&2; exit 2;; esac
compose=(docker compose -f "$(dirname "$0")/../../docker-compose.prod.yml")
pgb() { "${compose[@]}" exec -T -u postgres postgres pgbackrest --stanza=elepay "$@"; }
if ! pgb info >/dev/null 2>&1 || pgb info | grep -q "status: error (missing stanza path)"; then
  pgb stanza-create
fi
pgb check
pgb backup --type="$type"
pgb info
