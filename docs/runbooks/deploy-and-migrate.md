# Deploy and migrate

1. CI must be green: `mvn -B verify` (unit, Modulith, Testcontainers PostgreSQL 18 suite, migration clean-install and upgrade tests, OpenAPI contract), web typecheck/test/build, and the sandbox smoke and acceptance scripts.
2. Confirm backups are current: `elepay_backup_last_archived_age_seconds` under 120 and no backup alert firing. Before a release with migrations, also take a fresh base backup (`deploy/postgres/backup/backup.sh diff`) and note the time, as the restore point if the release must be undone ([backup-and-restore.md](backup-and-restore.md)).
3. Deploy the new image. Flyway applies new numbered migrations on the first instance to start; the others wait on Flyway's lock. Migrations are additive: existing migrations are never edited and historical GHS data is preserved (`MigrationIT` upgrades a database populated at V3).
4. Check `GET /actuator/health/readiness` on every replica and `GET /v1/ops/ledger/integrity` (all zeros).
5. Rollback: redeploy the previous image. Additive migrations are backward compatible with the previous release. Never run `flyway clean` or undo migrations against production.

Changing the API: run `ELEPAY_WRITE_OPENAPI=1 mvn verify -Dit.test=OpenApiContractIT` and commit the updated `docs/openapi.json` together with the change.
