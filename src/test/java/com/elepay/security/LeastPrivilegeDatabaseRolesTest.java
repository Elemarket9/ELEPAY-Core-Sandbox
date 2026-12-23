package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.elepay.common.Audit;
import com.elepay.common.FlywayMigrateOnly;
import com.elepay.common.IntegrityKeys;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.Container;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.ObjectMapper;

/**
 * End-to-end check of audit finding 6.1 against a real PostgreSQL: the init script creates the roles, the
 * one-shot runner migrates as elepay_migrator, and the runtime role elepay_app can do what the application
 * does but cannot rewrite the ledger, switch off triggers or run DDL.
 *
 * <p>Uses a fresh database in the cluster named by ELEPAY_TEST_DB_URL (with a superuser in
 * ELEPAY_TEST_DB_USER and {@code psql} on the PATH), otherwise its own postgres:18 container.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LeastPrivilegeDatabaseRolesTest {

    private static final Path INIT_SCRIPT = Path.of("deploy/postgres/init/10-elepay-roles.sh");
    private final String appPassword = "app-" + random();
    private final String migratorPassword = "mig-" + random();
    private final String database = "elepay_lp_" + random().substring(0, 12);

    private PostgreSQLContainer container;
    private String superUrl;
    private String superUser;
    private String superPassword;
    private String jdbcUrl;

    @BeforeAll
    void createRolesAndMigrate() throws Exception {
        String external = System.getenv("ELEPAY_TEST_DB_URL");
        if (external != null && !external.isBlank()) {
            assumeTrue(onPath("psql"), "psql is required to run the init script against ELEPAY_TEST_DB_URL");
            superUrl = external;
            superUser = System.getenv("ELEPAY_TEST_DB_USER");
            superPassword = System.getenv("ELEPAY_TEST_DB_PASSWORD");
        } else {
            try {
                container = new PostgreSQLContainer("postgres:18")
                        .withDatabaseName("postgres_admin").withUsername("bootstrap").withPassword("bootstrap");
                container.start();
            } catch (Exception e) {
                assumeTrue(false, "No PostgreSQL available: " + e.getMessage());
            }
            superUrl = container.getJdbcUrl();
            superUser = container.getUsername();
            superPassword = container.getPassword();
        }
        JdbcClient.create(ds(superUrl, superUser, superPassword)).sql("CREATE DATABASE " + database).update();
        jdbcUrl = superUrl.replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1");

        runInitScript();
        var result = FlywayMigrateOnly.run(Map.of(
                "ELEPAY_DB_URL", jdbcUrl,
                "ELEPAY_FLYWAY_USER", "elepay_migrator",
                "ELEPAY_FLYWAY_PASSWORD", migratorPassword));
        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isGreaterThan(50);
    }

    @AfterAll
    void dropDatabase() {
        try {
            if (jdbcUrl != null && container == null) {
                JdbcClient.create(ds(superUrl, superUser, superPassword))
                        .sql("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)").update();
            }
        } finally {
            if (container != null) container.stop();
        }
    }

    private void runInitScript() throws Exception {
        if (container != null) {
            container.copyFileToContainer(MountableFile.forHostPath(INIT_SCRIPT), "/tmp/10-elepay-roles.sh");
            Container.ExecResult r = container.execInContainer("env",
                    "POSTGRES_USER=" + superUser, "POSTGRES_DB=" + database,
                    "ELEPAY_APP_DB_PASSWORD=" + appPassword, "ELEPAY_FLYWAY_PASSWORD=" + migratorPassword,
                    "bash", "/tmp/10-elepay-roles.sh");
            assertThat(r.getExitCode()).as(r.getStderr()).isZero();
            return;
        }
        var uri = java.net.URI.create(superUrl.substring("jdbc:".length()));
        ProcessBuilder pb = new ProcessBuilder("bash", INIT_SCRIPT.toString()).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("PGHOST", uri.getHost());
        env.put("PGPORT", String.valueOf(uri.getPort() > 0 ? uri.getPort() : 5432));
        if (superPassword != null) env.put("PGPASSWORD", superPassword);
        env.put("POSTGRES_USER", superUser);
        env.put("POSTGRES_DB", database);
        env.put("ELEPAY_APP_DB_PASSWORD", appPassword);
        env.put("ELEPAY_FLYWAY_PASSWORD", migratorPassword);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
    }

    private JdbcClient app() {
        return JdbcClient.create(appDs());
    }

    private DataSource appDs() {
        return ds(jdbcUrl, "elepay_app", appPassword);
    }

    private JdbcClient migrator() {
        return JdbcClient.create(ds(jdbcUrl, "elepay_migrator", migratorPassword));
    }

    // ---- ProductionSafetyCheck boot assertion ------------------------------------------------------------

    @Test
    void bootCheckAcceptsElepayAppAndRefusesTheSuperuser() {
        assertThat(ProductionSafetyCheck.databaseRoleProblems(appDs())).isEmpty();
        assertThat(ProductionSafetyCheck.databaseRoleProblems(ds(jdbcUrl, "elepay_migrator", migratorPassword)))
                .anySatisfy(p -> assertThat(p).contains("is a superuser"));
        assertThat(app().sql("SELECT rolsuper FROM pg_roles WHERE rolname = current_user")
                .query(Boolean.class).single()).isFalse();
    }

    // ---- ownership ---------------------------------------------------------------------------------------

    @Test
    void everyElepayRelationAndRoutineIsOwnedByElepayOwner() {
        List<String> notOwned = migrator().sql("""
                SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND c.relkind IN ('r','p','v','m','S')
                  AND pg_get_userbyid(c.relowner) <> 'elepay_owner'
                  AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_class'::regclass
                                  AND d.objid = c.oid AND d.deptype = 'e')""")
                .query(String.class).list();
        assertThat(notOwned).isEmpty();
        assertThat(migrator().sql("SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = 'public'")
                .query(String.class).single()).isEqualTo("elepay_owner");
        assertThat(migrator().sql("""
                SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = 'public' AND p.prokind IN ('f','p') AND p.prorettype <> 'event_trigger'::regtype
                  AND pg_get_userbyid(p.proowner) <> 'elepay_owner'
                  AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_proc'::regclass
                                  AND d.objid = p.oid AND d.deptype = 'e')""")
                .query(Long.class).single()).isZero();
    }

    // ---- what elepay_app must NOT be able to do ------------------------------------------------------------

    @Test
    void immutableLedgerAndAuditTablesAreSelectInsertOnly() {
        for (String table : List.of("ledger_move", "ledger_operation", "journal_transaction", "journal_entry",
                "audit_log", "audit_checkpoint", "integrity_key")) {
            assertThat(privileges(table)).as(table).containsExactlyInAnyOrder("SELECT", "INSERT");
            String column = migrator().sql("""
                    SELECT column_name FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = :t AND is_identity = 'NO' AND is_generated = 'NEVER'
                    ORDER BY ordinal_position LIMIT 1""")
                    .param("t", table).query(String.class).single();
            assertDenied("UPDATE " + table + " SET " + column + " = " + column + " WHERE false");
            assertDenied("DELETE FROM " + table + " WHERE false");
            assertDenied("TRUNCATE " + table);
        }
    }

    @Test
    void theAppCannotSwitchOffTriggersOrRunDdl() {
        assertDenied("SET session_replication_role = replica");
        assertDenied("ALTER TABLE journal_entry DISABLE TRIGGER ALL");
        assertDenied("ALTER TABLE ledger_move OWNER TO elepay_app");
        assertDenied("CREATE TABLE elepay_app_probe (id int)");
        assertDenied("DROP TABLE ledger_move");
        assertDenied("COPY (SELECT 1) TO PROGRAM 'true'");
        assertDenied("SET ROLE elepay_owner");
        assertDenied("SELECT count(*) FROM journal_tx_in_progress");
        assertDenied("DELETE FROM payout WHERE false");
    }

    // ---- what elepay_app must still be able to do -----------------------------------------------------------

    @Test
    void operationalTablesAllowReadWriteAndOnlyListedTablesAllowDelete() {
        assertThat(privileges("payout")).containsExactlyInAnyOrder("SELECT", "INSERT", "UPDATE");
        assertThat(privileges("ledger_account")).containsExactlyInAnyOrder("SELECT", "INSERT", "UPDATE");
        assertThat(privileges("distributed_lock")).containsExactlyInAnyOrder("SELECT", "INSERT", "UPDATE", "DELETE");
        assertThat(privileges("flyway_schema_history")).containsExactly("SELECT");
        app().sql("SELECT id FROM ledger_account ORDER BY id LIMIT 1 FOR UPDATE").query(Long.class).optional();
        app().sql("DELETE FROM distributed_lock WHERE false").update();
    }

    @Test
    void everyTableTheApplicationDeletesFromAllowsDelete() throws Exception {
        // Audit 2026-12-20, finding DB-1: a DELETE the app issues against a table missing from afterMigrate's
        // list fails with 42501 in production only (removing a return domain, revoking a table QR link, every tap).
        var pattern = java.util.regex.Pattern.compile("(?i)DELETE\\s+FROM\\s+([a-z_][a-z0-9_]*)");
        var tables = new java.util.TreeSet<String>();
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                var m = pattern.matcher(Files.readString(f));
                while (m.find()) tables.add(m.group(1).toLowerCase(java.util.Locale.ROOT));
            }
        }
        assertThat(tables).contains("distributed_lock", "pos_tap_pass", "restaurant_table_link", "checkout_return_domain");
        for (String table : tables) {
            assertThat(privileges(table)).as(table).contains("DELETE");
            app().sql("DELETE FROM " + table + " WHERE false").update();
        }
    }

    @Test
    void theAppCannotOpenALedgerAccountWithABalance() {
        // Audit 2026-12-20, finding DB-2.
        assertThatThrownBy(() -> app().sql("""
                INSERT INTO ledger_account (code, owner_type, bucket, currency, allow_negative, balance)
                VALUES ('system:probe:' || gen_random_uuid(), 'system', 'clearing', 'GHS', false, 500000000)""").update())
                .isInstanceOf(DataAccessException.class)
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("55000"));
    }

    @Test
    void aTemporaryTriggerCannotChangeABalance() throws Exception {
        // Audit 2026-12-20, finding DB-2: a pg_temp trigger function runs at trigger depth 2 as elepay_app.
        try (var c = appDs().getConnection(); var st = c.createStatement()) {
            st.execute("CREATE TEMP TABLE probe_rows (x int)");
            st.execute("""
                    CREATE FUNCTION pg_temp.bump() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE public.ledger_account SET balance = balance + 1
                        WHERE id = (SELECT min(id) FROM public.ledger_account);
                        RETURN NEW;
                    END $$""");
            st.execute("CREATE TRIGGER probe_bump AFTER INSERT ON probe_rows FOR EACH ROW EXECUTE FUNCTION pg_temp.bump()");
            assertThatThrownBy(() -> st.execute("INSERT INTO probe_rows VALUES (1)"))
                    .isInstanceOf(java.sql.SQLException.class)
                    .satisfies(e -> assertThat(((java.sql.SQLException) e).getSQLState()).isEqualTo("55000"));
        }
    }

    @Test
    void aProposalCannotBeInsertedAlreadyApproved() {
        // Audit 2026-12-20, finding DB-2.
        assertThatThrownBy(() -> app().sql("""
                INSERT INTO maker_checker_proposal (id, action_type, resource_type, resource_id, payload, reason,
                    status, proposed_by, reviewed_by, proposed_at, expires_at)
                VALUES (gen_random_uuid(), 'FORCE_SETTLEMENT', 'settlement', 'all', '{}'::jsonb, 'probe',
                    'APPROVED', 'maker', 'someone-else', now(), now() + interval '1 hour')""").update())
                .isInstanceOf(DataAccessException.class)
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("42501"));
    }

    @Test
    void aBalancedJournalPostingStillMovesBalancesAsTheApp() {
        // journal_entry_apply now runs as the table owner; postings by elepay_app must still work.
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(appDs()));
        String a = "system:lp-a:" + random().substring(0, 8);
        String b = "system:lp-b:" + random().substring(0, 8);
        tx.executeWithoutResult(s -> {
            var db = JdbcClient.create(appDs());
            for (String code : List.of(a, b)) {
                db.sql("INSERT INTO ledger_account (code, owner_type, bucket, currency, allow_negative) "
                        + "VALUES (:c, 'system', 'clearing', 'GHS', true)").param("c", code).update();
            }
        });
        var dataSource = new org.springframework.jdbc.datasource.SingleConnectionDataSource(
                jdbcUrl, "elepay_app", appPassword, true);
        try {
            var db = JdbcClient.create(dataSource);
            var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
            new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(s -> {
                java.util.UUID id = java.util.UUID.randomUUID();
                db.sql("""
                        INSERT INTO journal_transaction (id, idempotency_scope, idempotency_key, request_hash, kind, description, metadata)
                        VALUES (:id, 'lp', CAST(:id AS text), 'h', 'probe', 'probe', '{}'::jsonb)""").param("id", id).update();
                db.sql("""
                        INSERT INTO journal_entry (transaction_id, line, account_id, currency, amount)
                        SELECT :id, 0, id, 'GHS', -700 FROM ledger_account WHERE code = :a
                        UNION ALL
                        SELECT :id, 1, id, 'GHS', 700 FROM ledger_account WHERE code = :b""")
                        .param("id", id).param("a", a).param("b", b).update();
            });
            assertThat(db.sql("SELECT balance FROM ledger_account WHERE code = :b").param("b", b)
                    .query(Long.class).single()).isEqualTo(700L);
        } finally {
            dataSource.destroy();
        }
    }

    @Test
    void auditAppendWorksWithSelectInsertOnly() {
        var keys = new IntegrityKeys(Base64.getEncoder().encodeToString(bytes(64)), "",
                pkcs8("Ed25519", null), pkcs8("ML-DSA", MLDSAParameterSpec.ml_dsa_65), false);
        var audit = new Audit(app(), new ObjectMapper(), keys);
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(appDs()));
        // Audit.recordEntry relies on a transaction-scoped advisory lock, as in the application.
        Audit.Entry first = tx.execute(s -> audit.recordEntry("it", "least_privilege.first", "test", Map.of("n", 1)));
        Audit.Entry second = tx.execute(s -> audit.recordEntry("it", "least_privilege.second", "test", Map.of("n", 2)));
        assertThat(second.prevHash()).isEqualTo(first.entryHash());
    }

    @Test
    void maintenanceFunctionsRunAsSecurityDefiner() {
        assertThat(app().sql("SELECT ensure_monthly_partitions(1)").query(Integer.class).single()).isNotNull();
        assertThat(app().sql("SELECT prune_idempotent_requests(30, 10)").query(Long.class).single()).isNotNull();
        assertThat(app().sql("SELECT archive_published_outbox_events(30, 10)").query(Integer.class).single()).isNotNull();
        assertThat(app().sql("SELECT nextval('audit_log_id_seq')").query(Long.class).single()).isPositive();
    }

    @Test
    void appCanValidateTheSchemaAndMigrationsAreIdempotent() {
        Flyway.configure().dataSource(jdbcUrl, "elepay_app", appPassword)
                .locations("classpath:db/migration").load().validate();
        var again = FlywayMigrateOnly.run(Map.of("ELEPAY_DB_URL", jdbcUrl,
                "ELEPAY_FLYWAY_PASSWORD", migratorPassword));
        assertThat(again.migrationsExecuted).isZero();
        assertThat(privileges("journal_entry")).containsExactlyInAnyOrder("SELECT", "INSERT");
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private List<String> privileges(String table) {
        return migrator().sql("""
                SELECT p FROM unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER']) p
                WHERE has_table_privilege('elepay_app', ('public.' || :t)::regclass, p)""")
                .param("t", table).query(String.class).list();
    }

    private void assertDenied(String sql) {
        assertThatThrownBy(() -> app().sql(sql).update())
                .as(sql)
                .isInstanceOf(DataAccessException.class)
                .satisfies(e -> assertThat(sqlState(e)).as(sql + " -> " + e.getMessage()).isEqualTo("42501"));
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException s && s.getSQLState() != null) return s.getSQLState();
        }
        return null;
    }

    private static DataSource ds(String url, String user, String password) {
        var ds = new DriverManagerDataSource(url, user, password == null ? "" : password);
        ds.setDriverClassName("org.postgresql.Driver");
        return ds;
    }

    private static boolean onPath(String binary) {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
            if (Files.isExecutable(Path.of(dir, binary))) return true;
        }
        return false;
    }

    private static String random() {
        return HexFormat.of().formatHex(bytes(16));
    }

    private static byte[] bytes(int n) {
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        return b;
    }

    private static String pkcs8(String algorithm, java.security.spec.AlgorithmParameterSpec spec) {
        try {
            if (java.security.Security.getProvider("BC") == null) {
                java.security.Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
            }
            var generator = java.security.KeyPairGenerator.getInstance(algorithm, "BC");
            if (spec != null) generator.initialize(spec);
            return Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
