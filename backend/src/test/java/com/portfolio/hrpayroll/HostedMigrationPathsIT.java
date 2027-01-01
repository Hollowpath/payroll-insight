package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.identity.PasswordGenerator;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

    /**
     * V27 (inactivity): existing sessions keep their original expiry, every row (revoked ones included, which the update guard would otherwise
     * refuse) gets last_seen_at = created_at, the guard is enabled again afterwards and still protects revoked rows, and the lifetime rule becomes
     * "positive, at most 8 hours" without disturbing a 15-minute row.
     */
    @Test
    void theInactivityMigrationKeepsEveryExistingSessionsExpiryAndBackfillsActiveExpiredAndRevokedRows() {
        createDatabase("mg", null);
        JdbcTemplate mg = admin("mg");
        runProvisioning(mg, "/db/provisioning/runtime_role.sql", "app.runtime_role_password", RUNTIME_PW);
        migrate("mg", PG.getUsername(), PG.getPassword(), "26");
        assertThat(mg.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name = 'auth_session' AND column_name = 'last_seen_at'", Long.class)).isZero();

        java.util.UUID account = java.util.UUID.randomUUID();
        java.util.UUID link = java.util.UUID.randomUUID();
        java.time.OffsetDateTime t0 = java.time.OffsetDateTime.parse("2026-12-20T10:00:00Z");
        mg.update("INSERT INTO user_identity (id, email, password_hash, role, employee_id, display_name, active, created_at) VALUES (?, 'admin@example.invalid', NULL, 'ADMIN', NULL, 'Test Admin', true, ?)", account, t0.minusDays(30));
        mg.update("INSERT INTO identity_link (id, user_identity_id, issuer, subject, status, created_at) VALUES (?, ?, 'https://idp.example.invalid/pool-1', 'synthetic-subject', 'ACTIVE', ?)", link, account, t0.minusDays(30));
        java.util.Map<String, java.util.UUID> rows = new java.util.LinkedHashMap<>();
        // active (inside its 15 minutes), expired (long past), revoked before its end, and revoked after it ended.
        record Seed(String name, java.time.OffsetDateTime created, java.time.OffsetDateTime revoked) {}
        for (Seed seed : List.of(new Seed("active", t0, null), new Seed("expired", t0.minusDays(2), null),
                new Seed("revoked", t0.minusMinutes(3), t0.minusMinutes(1)), new Seed("revokedAfterEnd", t0.minusDays(1), t0.minusDays(1).plusMinutes(20)))) {
            java.util.UUID tx = java.util.UUID.randomUUID();
            mg.update("INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at, consumed_at) VALUES (?, ?, ?, 'nonce-nonce-nonce-1', '/', ?, ?, ?)",
                    tx, (java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID()).replace("-", "").substring(0, 64),
                    (java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID()).replace("-", "").substring(0, 64),
                    seed.created().minusSeconds(60), seed.created().minusSeconds(60).plusMinutes(10), seed.created().minusSeconds(5));
            java.util.UUID id = java.util.UUID.randomUUID();
            mg.update("INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, created_at, expires_at, revoked_at, revoked_reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, (java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID()).replace("-", "").substring(0, 64), account, link, tx,
                    seed.created(), seed.created().plusMinutes(15), seed.revoked(), seed.revoked() == null ? null : "LOGOUT");
            rows.put(seed.name(), id);
        }
        java.util.Map<java.util.UUID, java.time.Instant> expiryBefore = new java.util.HashMap<>();
        for (java.util.UUID id : rows.values()) expiryBefore.put(id, mg.queryForObject("SELECT expires_at FROM auth_session WHERE id = ?", java.time.OffsetDateTime.class, id).toInstant());

        migrate("mg", PG.getUsername(), PG.getPassword(), "27");

        for (var e : rows.entrySet()) {
            assertThat(mg.queryForObject("SELECT expires_at FROM auth_session WHERE id = ?", java.time.OffsetDateTime.class, e.getValue()).toInstant())
                    .as(e.getKey() + " keeps its original expiry").isEqualTo(expiryBefore.get(e.getValue()));
            assertThat(mg.queryForObject("SELECT last_seen_at = created_at FROM auth_session WHERE id = ?", Boolean.class, e.getValue())).as(e.getKey() + " backfilled").isTrue();
            assertThat(mg.queryForObject("SELECT expires_at = created_at + interval '15 minutes' FROM auth_session WHERE id = ?", Boolean.class, e.getValue())).isTrue();
        }
        assertThat(mg.queryForObject("SELECT count(*) FROM auth_session WHERE revoked_at IS NOT NULL", Long.class)).as("revocations untouched").isEqualTo(2);
        assertThat(mg.queryForObject("SELECT count(*) FROM auth_session WHERE last_seen_at IS NULL", Long.class)).isZero();
        assertThat(mg.queryForObject("SELECT is_nullable FROM information_schema.columns WHERE table_name = 'auth_session' AND column_name = 'last_seen_at'", String.class)).isEqualTo("NO");
        assertThat(mg.queryForObject("SELECT tgenabled::text FROM pg_trigger WHERE tgname = 'auth_session_update_guard'", String.class)).as("the guard is back on").isEqualTo("O");
        // The guard protects again: a revoked row is immutable, a normal row may only move last_seen_at forward and inside the windows.
        assertThatThrownBy(() -> mg.update("UPDATE auth_session SET last_seen_at = last_seen_at + interval '1 minute' WHERE id = ?", rows.get("revoked")))
                .rootCause().hasMessageContaining("revoked session is immutable");
        assertThatThrownBy(() -> mg.update("UPDATE auth_session SET expires_at = expires_at + interval '1 hour' WHERE id = ?", rows.get("active")))
                .rootCause().hasMessageContaining("immutable");
        mg.update("UPDATE auth_session SET last_seen_at = last_seen_at + interval '1 minute' WHERE id = ?", rows.get("active"));
        assertThatThrownBy(() -> mg.update("UPDATE auth_session SET last_seen_at = created_at WHERE id = ?", rows.get("active"))).rootCause().hasMessageContaining("only moves forward");
        // The runtime role can record activity and nothing else on the row, and still cannot touch a revoked one.
        JdbcTemplate app = new JdbcTemplate(ds("mg", "hrpayroll_app", RUNTIME_PW));
        assertThat(app.update("UPDATE auth_session SET last_seen_at = last_seen_at + interval '1 minute' WHERE id = ?", rows.get("active"))).isEqualTo(1);
        assertThatThrownBy(() -> app.update("UPDATE auth_session SET expires_at = expires_at + interval '1 hour' WHERE id = ?", rows.get("active"))).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.update("UPDATE auth_session SET last_seen_at = last_seen_at + interval '1 minute' WHERE id = ?", rows.get("revoked")))
                .rootCause().hasMessageContaining("revoked session is immutable");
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

    static String hex() {
        return (java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID()).replace("-", "").substring(0, 64);
    }

    /**
     * V28 (cancelled_at): pending sign-ins survive the upgrade unchanged; live sessions are revoked, so an older version refuses them after a
     * rollback; the statements an older application version runs still
     * work (a rollback needs no down-migration) and cannot use a sign-in this version cancelled; the guard allows cancelled_at to be set once and
     * loosens nothing else.
     */
    @Test
    void theCancellationMigrationKeepsPendingSignInsAndOlderStatementsAndCannotBeUndone() {
        createDatabase("v28", null);
        JdbcTemplate owner = admin("v28");
        runProvisioning(owner, "/db/provisioning/runtime_role.sql", "app.runtime_role_password", RUNTIME_PW);
        migrate("v28", PG.getUsername(), PG.getPassword(), "27");
        JdbcTemplate app = new JdbcTemplate(ds("v28", "hrpayroll_app", RUNTIME_PW));

        java.util.UUID account = java.util.UUID.randomUUID();
        java.util.UUID link = java.util.UUID.randomUUID();
        java.time.OffsetDateTime now = java.time.OffsetDateTime.parse("2026-12-20T10:00:00Z");
        owner.update("INSERT INTO user_identity (id, email, password_hash, role, employee_id, display_name, active, created_at) VALUES (?, 'admin@example.invalid', NULL, 'ADMIN', NULL, 'Test Admin', true, ?)", account, now.minusDays(30));
        owner.update("INSERT INTO identity_link (id, user_identity_id, issuer, subject, status, created_at) VALUES (?, ?, 'https://idp.example.invalid/pool-1', 'synthetic-subject', 'ACTIVE', ?)", link, account, now.minusDays(30));
        // The older version's insert, consume and issue statements.
        String start = "INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at, step_up_account_id, step_up_session_id) "
                + "VALUES (?, ?, ?, 'nonce-nonce-nonce-1', '/', ?, ?, ?, ?)";
        String consume = "UPDATE auth_login_transaction SET consumed_at = ? WHERE id = ? AND consumed_at IS NULL AND expires_at > ?";
        String issue = "INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, created_at, expires_at, last_seen_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        java.util.UUID unconsumed = java.util.UUID.randomUUID();
        java.util.UUID exchanging = java.util.UUID.randomUUID();
        java.util.UUID signedIn = java.util.UUID.randomUUID();
        for (java.util.UUID tx : List.of(unconsumed, exchanging, signedIn)) app.update(start, tx, hex(), hex(), now, now.plusMinutes(10), null, null);
        for (java.util.UUID tx : List.of(exchanging, signedIn)) assertThat(app.update(consume, now, tx, now)).isEqualTo(1);
        String sessionHash = hex();
        app.update(issue, java.util.UUID.randomUUID(), sessionHash, account, link, signedIn, now, now.plusHours(8), now);
        // The older version's per-request lookup.
        String resolve = "SELECT count(*) FROM auth_session s JOIN identity_link l ON l.id = s.identity_link_id AND l.user_identity_id = s.user_identity_id "
                + "JOIN user_identity u ON u.id = s.user_identity_id WHERE s.token_hash = ? AND s.revoked_at IS NULL AND s.expires_at > ? AND s.last_seen_at > ? "
                + "AND l.status = 'ACTIVE' AND l.issuer = 'https://idp.example.invalid/pool-1' AND u.active "
                + "AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)";
        assertThat(app.queryForObject(resolve, Long.class, sessionHash, now, now.minusMinutes(30))).isEqualTo(1);
        String transactionColumns = "SELECT (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at, consumed_at, step_up_account_id, "
                + "step_up_session_id)::text FROM auth_login_transaction ORDER BY id";
        String sessionColumns = "SELECT (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, created_at, expires_at, last_seen_at)::text "
                + "FROM auth_session ORDER BY id";
        List<String> transactionsBefore = owner.queryForList(transactionColumns, String.class);
        List<String> sessionsBefore = owner.queryForList(sessionColumns, String.class);

        migrate("v28", PG.getUsername(), PG.getPassword(), "28");

        assertThat(owner.queryForList(transactionColumns, String.class)).isEqualTo(transactionsBefore);
        assertThat(owner.queryForList(sessionColumns, String.class)).isEqualTo(sessionsBefore);
        assertThat(owner.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE cancelled_at IS NOT NULL", Long.class)).isZero();
        assertThat(owner.queryForList("SELECT revoked_reason FROM auth_session", String.class)).containsExactly("OPERATOR");
        assertThat(app.queryForObject(resolve, Long.class, sessionHash, now, now.minusMinutes(30))).as("older code after a rollback").isZero();

        // Older statements still work on the new schema, including for a sign-in that was pending during the upgrade.
        assertThat(app.update(consume, now, unconsumed, now)).isEqualTo(1);
        app.update(issue, java.util.UUID.randomUUID(), hex(), account, link, exchanging, now.plusSeconds(1), now.plusHours(8), now.plusSeconds(1));
        java.util.UUID later = java.util.UUID.randomUUID();
        app.update(start, later, hex(), hex(), now, now.plusMinutes(10), null, null);

        // Cancelling: once, on consumed and unconsumed rows alike; an unconsumed one is consumed with it, so older code cannot use it.
        String cancel = "UPDATE auth_login_transaction SET cancelled_at = ?, consumed_at = COALESCE(consumed_at, ?) WHERE id = ? AND cancelled_at IS NULL";
        for (java.util.UUID tx : List.of(later, signedIn)) {
            assertThat(app.queryForList("SELECT id FROM auth_login_transaction WHERE id = ? FOR UPDATE", java.util.UUID.class, tx)).containsExactly(tx);
        }
        assertThat(app.update(cancel, now.plusSeconds(2), now.plusSeconds(2), later)).isEqualTo(1);
        assertThat(app.update(cancel, now.plusSeconds(2), now.plusSeconds(2), signedIn)).isEqualTo(1);
        assertThat(app.update(consume, now, later, now)).as("older code after a rollback").isZero();

        for (java.util.UUID tx : List.of(later, signedIn)) {
            for (String change : List.of("cancelled_at = NULL", "cancelled_at = cancelled_at + interval '1 second'")) {
                assertThatThrownBy(() -> app.update("UPDATE auth_login_transaction SET " + change + " WHERE id = ?", tx)).rootCause().hasMessageContaining("stays cancelled");
            }
        }
        for (String change : List.of("consumed_at = NULL", "consumed_at = consumed_at + interval '1 second'", "return_path = '/x'", "consumed_at = consumed_at")) {
            assertThatThrownBy(() -> owner.update("UPDATE auth_login_transaction SET " + change + " WHERE id = ?", exchanging))
                    .as(change).rootCause().hasMessageContaining("consumed login transaction is immutable");
        }
        assertThatThrownBy(() -> owner.update("UPDATE auth_login_transaction SET cancelled_at = ?, return_path = '/x' WHERE id = ?", now.plusSeconds(3), exchanging))
                .rootCause().hasMessageContaining("immutable");
        assertThatThrownBy(() -> app.update("UPDATE auth_login_transaction SET cancelled_at = ? WHERE id = ?", now.minusSeconds(1), exchanging))
                .rootCause().hasMessageContaining("ck_login_tx_cancelled");
        assertThatThrownBy(() -> app.update("UPDATE auth_login_transaction SET return_path = '/x' WHERE id = ?", exchanging)).rootCause().hasMessageContaining("permission denied");
    }

    /**
     * V29 (binder_hash index): a fresh database gets it; an upgrade from V28 with rows present adds the index and nothing else (rows, grants,
     * columns and triggers unchanged, the live session stays live); the statements the V28 application runs still work, so rolling the
     * application back is safe; and an older migrate image (migrations up to V28 only) tolerates the applied V29.
     */
    @Test
    void theBinderIndexMigrationAddsOnlyTheIndexAndAllowsTheV28ApplicationToKeepRunning(@TempDir Path upToV28) throws java.io.IOException {
        createDatabase("fresh29", null);
        JdbcTemplate fresh = admin("fresh29");
        runProvisioning(fresh, "/db/provisioning/runtime_role.sql", "app.runtime_role_password", RUNTIME_PW);
        migrate("fresh29", PG.getUsername(), PG.getPassword(), null);
        assertThat(binderIndex(fresh)).containsExactly(BINDER_INDEX);

        createDatabase("v29", null);
        JdbcTemplate owner = admin("v29");
        runProvisioning(owner, "/db/provisioning/runtime_role.sql", "app.runtime_role_password", RUNTIME_PW);
        migrate("v29", PG.getUsername(), PG.getPassword(), "28");
        assertThat(binderIndex(owner)).isEmpty();
        JdbcTemplate app = new JdbcTemplate(ds("v29", "hrpayroll_app", RUNTIME_PW));

        java.util.UUID account = java.util.UUID.randomUUID();
        java.util.UUID link = java.util.UUID.randomUUID();
        java.time.OffsetDateTime now = java.time.OffsetDateTime.parse("2026-12-20T10:00:00Z");
        owner.update("INSERT INTO user_identity (id, email, password_hash, role, employee_id, display_name, active, created_at) VALUES (?, 'admin@example.invalid', NULL, 'ADMIN', NULL, 'Test Admin', true, ?)", account, now.minusDays(30));
        owner.update("INSERT INTO identity_link (id, user_identity_id, issuer, subject, status, created_at) VALUES (?, ?, 'https://idp.example.invalid/pool-1', 'synthetic-subject', 'ACTIVE', ?)", link, account, now.minusDays(30));
        // The V28 application's statements.
        String start = "INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at, step_up_account_id, step_up_session_id) "
                + "VALUES (?, ?, ?, 'nonce-nonce-nonce-1', '/', ?, ?, ?, ?)";
        String consume = "UPDATE auth_login_transaction SET consumed_at = ? WHERE state_hash = ? AND binder_hash = ? AND consumed_at IS NULL AND cancelled_at IS NULL AND expires_at > ?";
        String issue = "INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, created_at, expires_at, last_seen_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        String lock = "SELECT id FROM auth_login_transaction WHERE binder_hash = ? ORDER BY id FOR UPDATE";
        String cancel = "UPDATE auth_login_transaction SET cancelled_at = GREATEST(?, created_at), consumed_at = COALESCE(consumed_at, GREATEST(?, created_at)) "
                + "WHERE binder_hash = ? AND cancelled_at IS NULL";
        String revoke = "UPDATE auth_session SET revoked_at = ?, revoked_reason = 'LOGOUT' WHERE revoked_at IS NULL AND login_transaction_id IN "
                + "(SELECT t.id FROM auth_login_transaction t WHERE t.binder_hash = ?)";

        java.util.UUID signedIn = java.util.UUID.randomUUID();
        java.util.UUID pending = java.util.UUID.randomUUID();
        java.util.UUID cancelled = java.util.UUID.randomUUID();
        String signedInState = hex(), signedInBinder = hex(), pendingState = hex(), pendingBinder = hex(), cancelledBinder = hex();
        app.update(start, signedIn, signedInState, signedInBinder, now, now.plusMinutes(10), null, null);
        app.update(start, pending, pendingState, pendingBinder, now, now.plusMinutes(10), null, null);
        app.update(start, cancelled, hex(), cancelledBinder, now, now.plusMinutes(10), null, null);
        assertThat(app.update(consume, now, signedInState, signedInBinder, now)).isEqualTo(1);
        app.update(issue, java.util.UUID.randomUUID(), hex(), account, link, signedIn, now, now.plusHours(8), now);
        assertThat(app.update(cancel, now, now, cancelledBinder)).isEqualTo(1);

        String transactions = "SELECT t::text FROM auth_login_transaction t ORDER BY id";
        String sessions = "SELECT s::text FROM auth_session s ORDER BY id";
        String columns = "SELECT table_name || '.' || column_name || ':' || data_type || ':' || is_nullable FROM information_schema.columns WHERE table_schema = 'public' ORDER BY 1";
        String columnGrants = "SELECT grantee || ':' || table_name || '.' || column_name || ':' || privilege_type FROM information_schema.column_privileges WHERE table_schema = 'public' ORDER BY 1";
        String triggers = "SELECT pg_get_triggerdef(oid) || ':' || tgenabled::text FROM pg_trigger WHERE NOT tgisinternal ORDER BY 1";
        String functions = "SELECT p.proname || ':' || p.prosrc FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE n.nspname = 'public' ORDER BY 1";
        String indexes = "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND indexname <> 'ix_login_tx_binder' ORDER BY 1";
        List<List<String>> before = new java.util.ArrayList<>();
        List<String> snapshot = List.of(transactions, sessions, columns, columnGrants, triggers, functions, indexes);
        for (String query : snapshot) before.add(owner.queryForList(query, String.class));
        List<String> runtimeGrants = grants(owner, "hrpayroll_app");
        List<String> maintenanceGrants = grants(owner, "hrpayroll_maint");

        var result = Flyway.configure().dataSource(url("v29"), PG.getUsername(), PG.getPassword()).locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("29")).load().migrate();

        assertThat(result.migrationsExecuted).isEqualTo(1);
        assertThat(binderIndex(owner)).containsExactly(BINDER_INDEX);
        assertThat(owner.queryForObject("SELECT indisvalid AND indisready FROM pg_index WHERE indexrelid = 'ix_login_tx_binder'::regclass", Boolean.class)).isTrue();
        for (int i = 0; i < snapshot.size(); i++) assertThat(owner.queryForList(snapshot.get(i), String.class)).as(snapshot.get(i)).isEqualTo(before.get(i));
        assertThat(grants(owner, "hrpayroll_app")).isEqualTo(runtimeGrants);
        assertThat(grants(owner, "hrpayroll_maint")).isEqualTo(maintenanceGrants);

        // The V28 application on the V29 schema: finish a pending sign-in, start another, sign out.
        assertThat(app.update(consume, now, pendingState, pendingBinder, now)).isEqualTo(1);
        app.update(issue, java.util.UUID.randomUUID(), hex(), account, link, pending, now, now.plusHours(8), now);
        app.update(start, java.util.UUID.randomUUID(), hex(), hex(), now, now.plusMinutes(10), null, null);
        assertThat(app.queryForList(lock, java.util.UUID.class, signedInBinder)).containsExactly(signedIn);
        assertThat(app.update(cancel, now.plusSeconds(1), now.plusSeconds(1), signedInBinder)).isEqualTo(1);
        assertThat(app.update(revoke, now.plusSeconds(1), signedInBinder)).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM auth_session WHERE revoked_at IS NULL", Long.class)).isEqualTo(1);

        // A migrate image built before V29: Flyway's default (ignore "*:future") accepts the applied version it does not have.
        var resolver = new org.springframework.core.io.support.PathMatchingResourcePatternResolver();
        for (var file : resolver.getResources("classpath:db/migration/V*.sql")) {
            String name = file.getFilename();
            if (name.startsWith("V29__")) continue;
            try (var in = file.getInputStream()) { Files.copy(in, upToV28.resolve(name)); }
        }
        var older = Flyway.configure().dataSource(url("v29"), PG.getUsername(), PG.getPassword())
                .locations("filesystem:" + upToV28.toAbsolutePath()).load();
        older.validate();
        assertThat(older.migrate().migrationsExecuted).isZero();
        assertThat(binderIndex(owner)).containsExactly(BINDER_INDEX);
    }

    static final String BINDER_INDEX = "CREATE INDEX ix_login_tx_binder ON public.auth_login_transaction USING btree (binder_hash)";

    static List<String> binderIndex(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = 'ix_login_tx_binder'", String.class);
    }
}
