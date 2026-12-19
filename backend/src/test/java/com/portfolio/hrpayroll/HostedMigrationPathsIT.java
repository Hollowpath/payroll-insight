package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.identity.PasswordGenerator;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Migration V18 and the maintenance-role provisioning boundary on a cluster of its own (so roles are really fresh): a fresh database,
 * an upgrade from V17 (the web runtime role's grants identical before and after), a second database in the same cluster (the
 * cluster-wide role already exists; CONNECT is per database), and a migration owner without CREATEROLE.
 */
class HostedMigrationPathsIT {
    static PostgreSQLContainer<?> PG;
    static final String PW = PasswordGenerator.generate();
    static final String RUNTIME_PW = PasswordGenerator.generate();
    static final String OWNER_PW = PasswordGenerator.generate();

    /** A new cluster per test: roles are cluster-wide, so each path must start with none of them. */
    @BeforeEach void start() {
        PG = new PostgreSQLContainer<>("postgres:16-alpine");
        PG.start();
    }

    @AfterEach void stop() { PG.stop(); }

    static String url(String db) { return PG.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + db + "$1"); }

    static DriverManagerDataSource ds(String db, String user, String pw) { return new DriverManagerDataSource(url(db), user, pw); }

    static JdbcTemplate admin(String db) { return new JdbcTemplate(ds(db, PG.getUsername(), PG.getPassword())); }

    static void createDatabase(String name, String owner) {
        admin(PG.getDatabaseName()).execute("CREATE DATABASE " + name + (owner == null ? "" : " OWNER " + owner));
    }

    static void runProvisioning(JdbcTemplate jdbc, String resource, String setting, String password) {
        try (var in = HostedMigrationPathsIT.class.getResourceAsStream(resource)) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            jdbc.execute((ConnectionCallback<Void>) con -> {
                try (var set = con.prepareStatement("SELECT set_config(?, ?, false)"); var st = con.createStatement()) {
                    set.setString(1, setting);
                    set.setString(2, password);
                    set.execute();
                    st.execute(sql);
                }
                return null;
            });
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void migrate(String db, String user, String pw, String target) {
        var cfg = Flyway.configure().dataSource(url(db), user, pw).locations("classpath:db/migration");
        if (target != null) cfg.target(MigrationVersion.fromVersion(target));
        cfg.load().migrate();
    }

    static List<String> grants(JdbcTemplate jdbc, String role) {
        return jdbc.queryForList("SELECT table_name || ':' || privilege_type FROM information_schema.role_table_grants WHERE grantee = ? ORDER BY 1", String.class, role);
    }

    static boolean can(JdbcTemplate admin, String role, String db) {
        return admin.queryForObject("SELECT has_database_privilege(?, ?, 'CONNECT')", Boolean.class, role, db);
    }

    @Test
    void freshUpgradeAndSharedClusterPathsWork() {
        // Database h1: provision the runtime role, migrate to V17 (the state before this change), snapshot, then upgrade.
        createDatabase("h1", null);
        JdbcTemplate h1 = admin("h1");
        runProvisioning(h1, "/db/provisioning/runtime_role.sql", "app.runtime_role_password", RUNTIME_PW);
        migrate("h1", PG.getUsername(), PG.getPassword(), "17");
        assertThat(h1.queryForObject("SELECT count(*) FROM pg_roles WHERE rolname = 'hrpayroll_maint'", Long.class)).isZero();
        List<String> runtimeBefore = grants(h1, "hrpayroll_app");

        migrate("h1", PG.getUsername(), PG.getPassword(), "18");                       // V18 on an upgrade (pinned: later migrations add their own grants)
        assertThat(h1.queryForObject("SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class)).isGreaterThanOrEqualTo(18);
        assertThat(grants(h1, "hrpayroll_app")).as("the web runtime role is not broadened").isEqualTo(runtimeBefore);
        assertThat(h1.queryForObject("SELECT rolcanlogin FROM pg_roles WHERE rolname = 'hrpayroll_maint'", Boolean.class)).as("no login until provisioned").isFalse();
        assertThat(can(h1, "hrpayroll_maint", "h1")).as("no CONNECT from the migration").isFalse();
        assertThat(grants(h1, "hrpayroll_maint")).containsExactly("auth_login_transaction:DELETE", "auth_login_transaction:SELECT", "auth_session:DELETE", "auth_session:SELECT");

        // Database h2 in the SAME cluster (a local or demo database, say): migrates fine, role already exists, still unreachable.
        createDatabase("h2", null);
        JdbcTemplate h2 = admin("h2");
        runProvisioning(h2, "/db/provisioning/runtime_role.sql", "app.runtime_role_password", RUNTIME_PW);
        migrate("h2", PG.getUsername(), PG.getPassword(), null);                       // fresh to the latest, role pre-exists cluster-wide
        assertThat(grants(h2, "hrpayroll_maint")).hasSize(4);

        // The owner provisions the maintenance login in the hosted database (h1) only.
        runProvisioning(h1, "/db/provisioning/maintenance_role.sql", "app.maintenance_role_password", PW);
        runProvisioning(h1, "/db/provisioning/maintenance_role.sql", "app.maintenance_role_password", PW);   // idempotent
        assertThat(can(h1, "hrpayroll_maint", "h1")).isTrue();
        assertThat(can(h1, "hrpayroll_maint", "h2")).as("a database sharing the cluster stays unreachable").isFalse();
        assertThatThrownBy(() -> new JdbcTemplate(ds("h2", "hrpayroll_maint", PW)).queryForObject("SELECT 1", Integer.class)).rootCause().hasMessageContaining("permission denied for database");
        JdbcTemplate maint = new JdbcTemplate(ds("h1", "hrpayroll_maint", PW));
        assertThat(maint.queryForObject("SELECT count(*) FROM auth_session", Long.class)).isZero();
        assertThatThrownBy(() -> maint.queryForObject("SELECT count(*) FROM identity_link", Long.class)).rootCause().hasMessageContaining("permission denied");
        assertThat(grants(h1, "hrpayroll_app")).isEqualTo(runtimeBefore);
    }

    @Test
    void aMigrationOwnerWithoutCreateRoleNeedsTheRolePrecreatedAndGetsAClearMessageOtherwise() {
        admin(PG.getDatabaseName()).execute("CREATE ROLE mig_owner LOGIN NOSUPERUSER NOCREATEROLE NOCREATEDB PASSWORD '" + OWNER_PW + "'");
        createDatabase("h3", "mig_owner");
        admin("h3").execute("GRANT ALL ON SCHEMA public TO mig_owner");
        runProvisioning(admin("h3"), "/db/provisioning/runtime_role.sql", "app.runtime_role_password", RUNTIME_PW);

        assertThatThrownBy(() -> migrate("h3", "mig_owner", OWNER_PW, null)).hasMessageContaining("hrpayroll_maint").hasMessageContaining("maintenance_role.sql");
        // A privileged user creates the role first (the documented step), then the same migration succeeds.
        runProvisioning(admin("h3"), "/db/provisioning/maintenance_role.sql", "app.maintenance_role_password", PW);
        migrate("h3", "mig_owner", OWNER_PW, null);
        assertThat(grants(admin("h3"), "hrpayroll_maint")).hasSize(4);
        assertThat(can(admin("h3"), "hrpayroll_maint", "h3")).isTrue();
    }

    @Test
    void v26BacksUpAnExistingConfirmingRowFromAV25Database() {
        createDatabase("h4", null);
        JdbcTemplate h4 = admin("h4");
        runProvisioning(h4, "/db/provisioning/runtime_role.sql", "app.runtime_role_password", RUNTIME_PW);
        migrate("h4", PG.getUsername(), PG.getPassword(), "25");
        // A change that was mid-confirmation when the V25 application stopped (FKs bypassed: this row only needs to exist).
        h4.execute((ConnectionCallback<Void>) con -> {
            try (var st = con.createStatement()) {
                st.execute("SET session_replication_role = replica");
                st.execute("INSERT INTO account_email_change (id, user_identity_id, new_email, initiated_by, state, created_at, expires_at, confirm_started_at) "
                        + "VALUES (gen_random_uuid(), gen_random_uuid(), 'mid@example.invalid', gen_random_uuid(), 'CONFIRMING', now() - interval '1 hour', now() + interval '1 hour', now() - interval '5 minutes')");
                st.execute("SET session_replication_role = DEFAULT");
            }
            return null;
        });

        migrate("h4", PG.getUsername(), PG.getPassword(), "26");                       // must not fail on the pre-existing row

        assertThat(h4.queryForObject("SELECT state FROM account_email_change", String.class)).isEqualTo("CONFIRMING");
        assertThat(h4.queryForObject("SELECT confirm_attempt IS NOT NULL FROM account_email_change", Boolean.class)).as("given its own attempt id").isTrue();
        assertThat(h4.queryForObject("SELECT confirm_started_at IS NOT NULL FROM account_email_change", Boolean.class)).as("lease kept for reconcile").isTrue();
        assertThatThrownBy(() -> h4.update("UPDATE account_email_change SET confirm_attempt = NULL")).hasMessageContaining("ck_email_change_attempt");
    }
}
