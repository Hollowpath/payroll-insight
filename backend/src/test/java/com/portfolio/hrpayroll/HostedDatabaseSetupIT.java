package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.hostedauth.HostedCleanupCommand;
import com.portfolio.hrpayroll.security.AuthMode;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * The hosted database setup path, rehearsed on a disposable PostgreSQL 16 cluster with a NON-superuser migration account: it can log
 * in, owns the hosted database and has CREATEROLE, and nothing else. The real provisioning scripts (backend/docker) run inside the
 * server's container, in the documented order: runtime role, Flyway, then the explicit hosted-only maintenance step.
 *
 * <p>The server logs every statement (log_statement=all, errors with their statement), so the secret-safe logging protections are
 * tested against a log that would reveal a leak. TEST-ONLY synthetic canaries stand in for passwords.
 */
class HostedDatabaseSetupIT {
    static final String MIGRATOR = "hrp_migrator";
    static final String HOSTED = "hosted";
    static final String LOCAL = "localdb";

    PostgreSQLContainer<?> pg;
    final String migratorPw = hex();
    final String runtimePw = hex();
    final String maintPw = hex();

    static String hex() { return UUID.randomUUID().toString().replace("-", ""); }

    @BeforeEach
    void start() {
        pg = new PostgreSQLContainer<>("postgres:16-alpine")
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "provision-role.sh").toAbsolutePath(), 0755), "/usr/local/bin/provision-role.sh")
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of("docker", "provision-maintenance.sh").toAbsolutePath(), 0755), "/usr/local/bin/provision-maintenance.sh")
                .withCopyFileToContainer(MountableFile.forClasspathResource("db/provisioning/runtime_role.sql"), "/provisioning/runtime_role.sql")
                .withCopyFileToContainer(MountableFile.forClasspathResource("db/provisioning/maintenance_role.sql"), "/provisioning/maintenance_role.sql");
        pg.start();
        // The privileged, one-time, out-of-band step (on RDS this is what the master user is for): the migration account and the databases.
        JdbcTemplate su = superuser();
        su.execute("CREATE ROLE " + MIGRATOR + " LOGIN NOSUPERUSER NOCREATEDB CREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD '" + migratorPw + "'");
        su.execute("CREATE DATABASE " + HOSTED + " OWNER " + MIGRATOR);
        su.execute("CREATE DATABASE " + LOCAL + " OWNER " + MIGRATOR);
        // Only now does the server start recording every statement and every failed statement, so the log holds nothing from this
        // fixture (which states the migration account's password in SQL) and any secret found in it came from the code under test.
        su.execute("ALTER SYSTEM SET log_statement = 'all'");
        su.execute("ALTER SYSTEM SET log_min_error_statement = 'error'");
        su.execute("ALTER SYSTEM SET log_min_duration_statement = 0");
        su.queryForObject("SELECT pg_reload_conf()", Boolean.class);
        try {
            Thread.sleep(500);                                                 // the reload is asynchronous
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @AfterEach
    void stop() { pg.stop(); }

    // ---- plumbing ---------------------------------------------------------------------------------------------------------------

    String url(String db) { return pg.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + db + "$1"); }

    JdbcTemplate as(String db, String user, String pw) { return new JdbcTemplate(new DriverManagerDataSource(url(db), user, pw)); }

    JdbcTemplate superuser() { return superuser(pg.getDatabaseName()); }

    JdbcTemplate superuser(String db) { return as(db, pg.getUsername(), pg.getPassword()); }

    JdbcTemplate migrator(String db) { return as(db, MIGRATOR, migratorPw); }

    void grantLogProtections() {
        superuser().execute("GRANT SET ON PARAMETER log_min_error_statement, log_error_verbosity, log_statement, log_min_duration_statement TO " + MIGRATOR);
    }

    record Run(int exit, String output) {}

    /** Runs one of the real scripts inside the server container as the migration account; stdout and stderr together. */
    Run script(String name, String db, String arg, String extraEnv) throws Exception {
        String cmd = "POSTGRES_HOST=127.0.0.1 POSTGRES_DB='" + db + "' POSTGRES_USER='" + MIGRATOR + "' POSTGRES_PASSWORD='" + migratorPw + "' " + extraEnv
                + " sh /usr/local/bin/" + name + (arg == null ? "" : " " + arg) + " 2>&1";
        var result = pg.execInContainer("sh", "-c", cmd);
        return new Run(result.getExitCode(), result.getStdout() + result.getStderr());
    }

    Run runtimeRole(String db, String password) throws Exception { return script("provision-role.sh", db, "runtime", "APP_DB_PASSWORD='" + password + "'"); }

    Run maintenanceRole(String db, String password) throws Exception { return script("provision-maintenance.sh", db, null, "MAINT_DB_PASSWORD='" + password + "'"); }

    /** Flyway as the migration account (not the superuser), as the migrate job does. */
    void flyway(String db, String target) {
        var cfg = Flyway.configure().dataSource(url(db), MIGRATOR, migratorPw).locations("classpath:db/migration");
        if (target != null) cfg.target(MigrationVersion.fromVersion(target));
        cfg.load().migrate();
    }

    List<String> grants(JdbcTemplate jdbc, String role) {
        return jdbc.queryForList("SELECT table_name || ':' || privilege_type FROM information_schema.role_table_grants WHERE grantee = ? ORDER BY 1", String.class, role);
    }

    /** The server log, once a marker statement written after the work being checked has reached it (so a leak would already be there). */
    String logsAfterWork() throws Exception {
        String marker = "LOGMARK_" + hex();
        superuser().queryForObject("SELECT '" + marker + "'", String.class);
        for (int i = 0; i < 100; i++) {
            String logs = pg.getLogs();
            if (logs.contains(marker)) return logs;
            Thread.sleep(100);
        }
        throw new IllegalStateException("the log marker never arrived");
    }

    // ---- fresh installation, in the documented order -----------------------------------------------------------------------------

    @Test
    void freshSetupInTheDocumentedOrderStartsTheAppAndRunsCleanupAndKeepsTheLocalDatabaseUnreachable() throws Exception {
        grantLogProtections();

        // 1. runtime role (every database); 2. Flyway; 3. the explicit hosted-only maintenance step.
        Run runtime = runtimeRole(HOSTED, runtimePw);
        assertThat(runtime.exit()).as(runtime.output()).isZero();
        assertThat(runtime.output()).doesNotContain(runtimePw).doesNotContain(migratorPw);
        flyway(HOSTED, null);
        assertThat(superuser().queryForObject("SELECT rolcanlogin FROM pg_roles WHERE rolname = 'hrpayroll_maint'", Boolean.class)).as("Flyway alone gives no login").isFalse();
        Run maint = maintenanceRole(HOSTED, maintPw);
        assertThat(maint.exit()).as(maint.output()).isZero();
        assertThat(maint.output()).doesNotContain(maintPw).doesNotContain(migratorPw);
        assertThat(maintenanceRole(HOSTED, maintPw).exit()).as("repeatable").isZero();

        // The roles and their privileges.
        assertThat(superuser().queryForObject("SELECT rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication FROM pg_roles WHERE rolname = 'hrpayroll_app'", Boolean.class)).isFalse();
        assertThat(grants(superuser(HOSTED), "hrpayroll_maint")).containsExactly("auth_login_transaction:DELETE", "auth_login_transaction:SELECT", "auth_session:DELETE", "auth_session:SELECT");
        assertThat(grants(superuser(HOSTED), "hrpayroll_app")).as("the web role cannot delete hosted rows").doesNotContain("auth_session:DELETE", "auth_login_transaction:DELETE");

        // A local database in the SAME cluster: runtime role and Flyway only (no maintenance step), so the cleanup role cannot reach it.
        assertThat(runtimeRole(LOCAL, runtimePw).exit()).isZero();
        flyway(LOCAL, null);
        assertThat(superuser().queryForObject("SELECT has_database_privilege('hrpayroll_maint', ?, 'CONNECT')", Boolean.class, LOCAL)).isFalse();
        assertThat(superuser().queryForObject("SELECT has_database_privilege('hrpayroll_maint', ?, 'CONNECT')", Boolean.class, HOSTED)).isTrue();
        assertThatThrownBy(() -> as(LOCAL, "hrpayroll_maint", maintPw).queryForObject("SELECT 1", Integer.class)).rootCause().hasMessageContaining("permission denied for database");

        // The web app starts with the restricted role only.
        Map<String, String> app = new HashMap<>(HostedTestSupport.settings(null));
        app.put("spring.datasource.url", url(HOSTED));
        app.put("spring.datasource.username", "hrpayroll_app");
        app.put("spring.datasource.password", runtimePw);
        try (ConfigurableApplicationContext context = HostedTestSupport.startServer(List.of("hosted"), app)) {
            assertThat(context.getBeansOfType(AuthMode.class).values()).containsExactly(AuthMode.HOSTED);
        }

        // The cleanup command runs with its own role and removes an old finished transaction.
        JdbcTemplate owner = migrator(HOSTED);
        UUID old = UUID.randomUUID();
        Instant expired = Instant.now().minus(Duration.ofDays(3));
        owner.update("INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at) VALUES (?, ?, ?, 'nonce-nonce-nonce-1', '/', ?, ?)",
                old, hex() + hex(), hex() + hex(), java.sql.Timestamp.from(expired.minusSeconds(600)), java.sql.Timestamp.from(expired));
        Map<String, String> cleanup = Map.of("spring.datasource.url", url(HOSTED));
        try (ConfigurableApplicationContext ctx = HostedTestSupport.startMaintenance("hrpayroll_maint", maintPw, cleanup, "hosted", "maintenance")) {
            HostedCleanupCommand cmd = ctx.getBean(HostedCleanupCommand.class);
            assertThat(cmd.getExitCode()).isZero();
            assertThat(cmd.outcome()).startsWith("command=cleanup sessions=0 transactions=1 ").endsWith("complete=true");
        }
        assertThat(owner.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE id = ?", Long.class, old)).isZero();

        // The same command against the local database is refused by PostgreSQL itself, before any command logic.
        Throwable denied = null;
        try (ConfigurableApplicationContext ignored = HostedTestSupport.startMaintenance("hrpayroll_maint", maintPw, Map.of("spring.datasource.url", url(LOCAL)), "hosted", "maintenance")) {
            // must not start
        } catch (Throwable t) {
            denied = t;
        }
        assertThat(denied).isNotNull();
        // (The cause is wrapped by the persistence layer, so the denial itself is asserted above with a direct connection.)

        // None of the passwords reached the server log, which records every statement.
        assertThat(logsAfterWork()).doesNotContain(runtimePw).doesNotContain(maintPw).doesNotContain(migratorPw);
    }

    // ---- upgrade from the previous released schema ---------------------------------------------------------------------------------

    @Test
    void upgradeFromTheLastPreHostedReleaseKeepsDataAndDoesNotBroadenTheWebRole() throws Exception {
        grantLogProtections();
        assertThat(runtimeRole(HOSTED, runtimePw).exit()).isZero();
        flyway(HOSTED, "14");                                                          // the released schema before hosted authentication
        JdbcTemplate owner = migrator(HOSTED);
        List<String> before = grants(owner, "hrpayroll_app");
        Long glossary = owner.queryForObject("SELECT count(*) FROM payslip_glossary_version", Long.class);
        List<String> tablesBefore = owner.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'", String.class);
        assertThat(glossary).isPositive();
        assertThat(owner.queryForObject("SELECT count(*) FROM pg_roles WHERE rolname = 'hrpayroll_maint'", Long.class)).isZero();

        flyway(HOSTED, null);                                                          // V15 to the latest, as the same non-superuser
        assertThat(owner.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE NOT success", Long.class)).isZero();
        assertThat(owner.queryForObject("SELECT count(*) FROM payslip_glossary_version", Long.class)).isEqualTo(glossary);
        List<String> after = grants(owner, "hrpayroll_app");
        assertThat(after).containsAll(before);
        for (String added : after.stream().filter(g -> !before.contains(g)).toList()) {
            assertThat(tablesBefore).as("a new grant on a pre-existing table: " + added).doesNotContain(added.substring(0, added.indexOf(':')));
        }
        assertThat(after).doesNotContain("auth_session:DELETE", "auth_login_transaction:DELETE");

        assertThat(maintenanceRole(HOSTED, maintPw).exit()).isZero();
        assertThat(as(HOSTED, "hrpayroll_maint", maintPw).queryForObject("SELECT count(*) FROM auth_session", Long.class)).isZero();

        // Re-running a step (a password rotation) works for the non-superuser too: only login and password change.
        String rotated = hex();
        assertThat(runtimeRole(HOSTED, rotated).exit()).isZero();
        assertThat(as(HOSTED, "hrpayroll_app", rotated).queryForObject("SELECT current_user", String.class)).isEqualTo("hrpayroll_app");
        assertThatThrownBy(() -> as(HOSTED, "hrpayroll_app", runtimePw).queryForObject("SELECT 1", Integer.class)).rootCause().hasMessageContaining("password authentication failed");
    }

    // ---- the secret-safe logging protections ---------------------------------------------------------------------------------------

    @Test
    void theLoggingProtectionsAreRequiredAndNoSecretReachesTheServerLog() throws Exception {
        // The control: without the protections this server's log DOES show a secret sent in a statement.
        String control = "CONTROL" + hex();
        superuser().queryForObject("SELECT set_config('app.control', '" + control + "', false)", String.class);
        assertThat(logsAfterWork()).as("the log must be able to reveal a leak, or this test proves nothing").contains(control);

        // A migration account that cannot set the four settings: the run stops BEFORE the password is sent, and says why.
        Run refused = runtimeRole(HOSTED, runtimePw);
        assertThat(refused.exit()).isEqualTo(1);
        assertThat(refused.output()).contains("secret-safe logging protections").contains("GRANT SET ON PARAMETER").doesNotContain(runtimePw).doesNotContain(migratorPw);
        assertThat(superuser().queryForObject("SELECT count(*) FROM pg_roles WHERE rolname = 'hrpayroll_app'", Long.class)).as("nothing was provisioned").isZero();
        Run maintRefused = maintenanceRole(HOSTED, maintPw);
        assertThat(maintRefused.exit()).isEqualTo(1);
        assertThat(maintRefused.output()).doesNotContain(maintPw);
        assertThat(superuser().queryForObject("SELECT count(*) FROM pg_roles WHERE rolname = 'hrpayroll_maint'", Long.class)).isZero();
        assertThat(logsAfterWork()).doesNotContain(runtimePw).doesNotContain(maintPw);

        // With the explicit grant the same run succeeds and the log stays clean.
        grantLogProtections();
        Run ok = runtimeRole(HOSTED, runtimePw);
        assertThat(ok.exit()).as(ok.output()).isZero();
        assertThat(as(HOSTED, "hrpayroll_app", runtimePw).queryForObject("SELECT current_user", String.class)).isEqualTo("hrpayroll_app");

        // A failure AFTER the password was sent: the cleanup role already exists but was created by someone else, so the migration
        // account may not alter it. The run fails with only the generic message, and the failed statement is not in the log.
        superuser().execute("CREATE ROLE hrpayroll_maint NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT");
        Run failed = maintenanceRole(HOSTED, maintPw);
        assertThat(failed.exit()).isEqualTo(1);
        assertThat(failed.output()).contains("details are withheld").doesNotContain(maintPw);
        String logs = logsAfterWork();
        assertThat(logs).as("the failure did happen on the server").contains("permission denied");
        assertThat(logs).doesNotContain(runtimePw).doesNotContain(maintPw).doesNotContain(migratorPw);
        // The documented remedy: the account holds ADMIN on the role it must manage.
        superuser().execute("GRANT hrpayroll_maint TO " + MIGRATOR + " WITH ADMIN OPTION");
        assertThat(maintenanceRole(HOSTED, maintPw).exit()).isZero();
        assertThat(logsAfterWork()).doesNotContain(maintPw);
    }

    // ---- the maintenance step is explicit and validated ------------------------------------------------------------------------------

    @Test
    void theMaintenanceStepIsSeparateAndRejectsBadInputBeforeTouchingTheDatabase() throws Exception {
        grantLogProtections();
        Run shortPw = maintenanceRole(HOSTED, "short");
        assertThat(shortPw.exit()).isEqualTo(1);
        assertThat(shortPw.output()).contains("at least 16 characters").contains("nothing was sent");
        Run badChars = script("provision-maintenance.sh", HOSTED, null, "MAINT_DB_PASSWORD='" + hex() + "\"quote;'");
        assertThat(badChars.exit()).isEqualTo(1);
        assertThat(badChars.output()).contains("may contain only");
        Run wrongRole = script("provision-maintenance.sh", HOSTED, null, "MAINT_DB_PASSWORD='" + maintPw + "' MAINT_DB_USER=somebody_else");
        assertThat(wrongRole.exit()).isEqualTo(1);
        assertThat(wrongRole.output()).contains("MAINT_DB_USER must be hrpayroll_maint");
        Run missing = script("provision-maintenance.sh", HOSTED, null, "");
        assertThat(missing.exit()).isEqualTo(1);
        assertThat(missing.output()).contains("MAINT_DB_PASSWORD is required");
        assertThat(script("provision-role.sh", HOSTED, "bogus", "").exit()).isEqualTo(2);
        assertThat(superuser().queryForObject("SELECT count(*) FROM pg_roles WHERE rolname = 'hrpayroll_maint'", Long.class)).as("no role from rejected input").isZero();

        // The runtime path never creates the cleanup login: migrating and provisioning the runtime role leaves the cleanup role absent
        // until the explicit step runs (the migration itself only makes a NOLOGIN role).
        assertThat(runtimeRole(HOSTED, runtimePw).exit()).isZero();
        flyway(HOSTED, null);
        assertThat(superuser().queryForObject("SELECT rolcanlogin FROM pg_roles WHERE rolname = 'hrpayroll_maint'", Boolean.class)).isFalse();
        assertThat(superuser().queryForObject("SELECT has_database_privilege('hrpayroll_maint', ?, 'CONNECT')", Boolean.class, HOSTED)).isFalse();
        assertThat(maintenanceRole(HOSTED, maintPw).exit()).isZero();
        assertThat(superuser().queryForObject("SELECT has_database_privilege('hrpayroll_maint', ?, 'CONNECT')", Boolean.class, HOSTED)).isTrue();

        // A role that is no longer the restricted one is refused (not silently repaired, which this account may not do), and its
        // password is left as it was.
        superuser().execute("ALTER ROLE hrpayroll_maint CREATEDB");
        String other = hex();
        Run privileged = maintenanceRole(HOSTED, other);
        assertThat(privileged.exit()).isEqualTo(1);
        assertThat(privileged.output()).doesNotContain(other);
        assertThat(as(HOSTED, "hrpayroll_maint", maintPw).queryForObject("SELECT current_user", String.class)).isEqualTo("hrpayroll_maint");
    }
}
