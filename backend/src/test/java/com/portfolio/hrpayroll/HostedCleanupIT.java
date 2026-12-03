package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.hostedauth.HostedAuthCleanup;
import com.portfolio.hrpayroll.hostedauth.HostedCleanupCommand;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.context.WebApplicationContext;

/**
 * The hosted-auth cleanup against PostgreSQL: the 24-hour boundary (expiry and revocation, whichever came first), live sessions kept,
 * sessions before transactions (foreign key), bounded batches, repeat runs, identity links and audit rows preserved, and the
 * privileges: the cleanup role can only read and delete the two session tables, and the web runtime role still cannot delete anything.
 */
class HostedCleanupIT {
    static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");
    static final JdbcTemplate OWNER = IntegrationTestBase.OWNER_JDBC;
    static final JdbcTemplate MAINT = connect(IntegrationTestBase.MAINT_ROLE, IntegrationTestBase.MAINT_PASSWORD);
    static final JdbcTemplate RUNTIME = connect(IntegrationTestBase.RUNTIME_ROLE, IntegrationTestBase.RUNTIME_PASSWORD);

    static JdbcTemplate connect(String user, String password) {
        return new JdbcTemplate(new DriverManagerDataSource(IntegrationTestBase.POSTGRES.getJdbcUrl(), user, password));
    }

    UUID account;
    UUID link;

    @BeforeEach
    void seed() {
        HostedTestSupport.cleanDatabase();
        account = UUID.randomUUID();
        link = UUID.randomUUID();
        OWNER.update("INSERT INTO user_identity (id, email, password_hash, role, employee_id, display_name, active, created_at) "
                + "VALUES (?, 'admin@example.invalid', NULL, 'ADMIN', NULL, 'Test Admin', true, ?)", account, at(NOW.minus(Duration.ofDays(30))));
        OWNER.update("INSERT INTO identity_link (id, user_identity_id, issuer, subject, status, created_at) VALUES (?, ?, 'https://idp.example.invalid/pool-1', 'synthetic-subject', 'ACTIVE', ?)",
                link, account, at(NOW.minus(Duration.ofDays(30))));
        OWNER.update("INSERT INTO audit_event (id, occurred_at, actor_label, action, target_type, target_id, summary) VALUES (?, ?, 'TEST', 'SIGN_IN', 'X', ?, '{}')",
                UUID.randomUUID(), at(NOW.minus(Duration.ofDays(3))), UUID.randomUUID());
    }

    @AfterEach
    void clean() { HostedTestSupport.cleanDatabase(); }

    static OffsetDateTime at(Instant i) { return OffsetDateTime.ofInstant(i, ZoneOffset.UTC); }

    HostedAuthCleanup cleanup(int batchSize, int maxBatches) {
        return new HostedAuthCleanup(MAINT, new OperationalClock(Clock.fixed(NOW, ZoneOffset.UTC)), batchSize, maxBatches);
    }

    /** A consumed transaction (10 minutes, created one minute before the session) and its session (15 minutes, optionally revoked). */
    UUID session(Instant created, Instant revokedAt) {
        UUID tx = UUID.randomUUID();
        Instant txCreated = created.minusSeconds(60);
        OWNER.update("INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at, consumed_at) VALUES (?, ?, ?, 'nonce-nonce-nonce-1', '/', ?, ?, ?)",
                tx, hex(), hex(), at(txCreated), at(txCreated.plusSeconds(600)), at(txCreated.plusSeconds(55)));
        UUID id = UUID.randomUUID();
        OWNER.update("INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, created_at, expires_at, revoked_at, revoked_reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, hex(), account, link, tx, at(created), at(created.plusSeconds(900)), revokedAt == null ? null : at(revokedAt), revokedAt == null ? null : "LOGOUT");
        return id;
    }

    /** A transaction on its own (never consumed into a session): expires at the given instant. */
    UUID bareTransaction(Instant expires) {
        UUID tx = UUID.randomUUID();
        Instant created = expires.minusSeconds(600);
        OWNER.update("INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at) VALUES (?, ?, ?, 'nonce-nonce-nonce-2', '/', ?, ?)",
                tx, hex(), hex(), at(created), at(expires));
        return tx;
    }

    static String hex() { return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, 64); }

    Set<UUID> ids(String table) { return new HashSet<>(OWNER.queryForList("SELECT id FROM " + table, UUID.class)); }

    long count(String table) { return OWNER.queryForObject("SELECT count(*) FROM " + table, Long.class); }

    // ---- retention boundary, live sessions, order ----------------------------------------------------------------------------

    @Test
    void theRetentionBoundaryLiveSessionsAndDeletionOrderAreRespected() {
        Instant h24 = NOW.minus(Duration.ofHours(24));
        UUID expiredAtBoundary = session(h24.minusSeconds(900), null);                            // expires exactly 24 h ago: eligible
        UUID expiredJustInside = session(h24.minusSeconds(900).plusSeconds(1), null);             // 1 s short of 24 h: kept
        UUID revokedAtBoundary = session(h24.minus(Duration.ofMinutes(5)), h24);                  // revoked exactly 24 h ago, expiry later: eligible
        UUID revokedJustInside = session(h24.minus(Duration.ofMinutes(4)), h24.plusSeconds(1));   // revoked 23 h 59 m 59 s ago: kept
        UUID liveFresh = session(NOW.minus(Duration.ofMinutes(5)), null);                         // live
        UUID liveEnding = session(NOW.minus(Duration.ofMinutes(14)), null);                       // live, expires in a minute
        UUID recentlyExpired = session(NOW.minus(Duration.ofHours(3)), null);                     // expired 2 h 45 m ago: kept
        UUID oldestSession = session(NOW.minus(Duration.ofDays(40)), null);                       // long gone: eligible
        UUID bareOld = bareTransaction(h24);                                                      // expired exactly 24 h ago, no session: eligible
        UUID bareJustInside = bareTransaction(h24.plusSeconds(1));                                // kept
        UUID bareLive = bareTransaction(NOW.plusSeconds(300));                                    // unconsumed, unexpired: kept
        UUID bareExpiredRecently = bareTransaction(NOW.minus(Duration.ofHours(2)));               // kept
        Set<UUID> txBefore = ids("auth_login_transaction");
        long links = count("identity_link"), audit = count("audit_event"), accounts = count("user_identity");

        // The foreign key makes the order necessary: a transaction cannot go while its session exists.
        UUID txOfKeptSession = OWNER.queryForObject("SELECT login_transaction_id FROM auth_session WHERE id = ?", UUID.class, expiredJustInside);
        assertThatThrownBy(() -> MAINT.update("DELETE FROM auth_login_transaction WHERE id = ?", txOfKeptSession)).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("violates foreign key");

        HostedAuthCleanup.Result r = cleanup(100, 10).run();

        assertThat(r.sessionsDeleted()).isEqualTo(3);
        assertThat(ids("auth_session")).containsExactlyInAnyOrder(expiredJustInside, revokedJustInside, liveFresh, liveEnding, recentlyExpired);
        // Transactions: two deleted sessions' own, plus bareOld. The old transaction of a KEPT session stays.
        // (The revoked-at-boundary session's own transaction expired only minutes ago, so it is still inside its retention.)
        assertThat(r.transactionsDeleted()).isEqualTo(3);
        Set<UUID> txAfter = ids("auth_login_transaction");
        assertThat(txAfter).contains(bareJustInside, bareLive, bareExpiredRecently, txOfKeptSession).doesNotContain(bareOld);
        assertThat(txAfter).hasSize(txBefore.size() - 3);
        assertThat(OWNER.queryForObject("SELECT count(*) FROM auth_session s WHERE NOT EXISTS (SELECT 1 FROM auth_login_transaction t WHERE t.id = s.login_transaction_id)", Long.class)).isZero();
        assertThat(r.complete()).isTrue();
        assertThat(expiredAtBoundary).isNotEqualTo(revokedAtBoundary).isNotEqualTo(oldestSession);

        // Links, accounts and audit rows are untouched.
        assertThat(count("identity_link")).isEqualTo(links);
        assertThat(count("audit_event")).isEqualTo(audit);
        assertThat(count("user_identity")).isEqualTo(accounts);

        // A repeat run changes nothing.
        Set<UUID> sessionsNow = ids("auth_session");
        HostedAuthCleanup.Result again = cleanup(100, 10).run();
        assertThat(again).isEqualTo(new HostedAuthCleanup.Result(0, 0, 0, true));
        assertThat(ids("auth_session")).isEqualTo(sessionsNow);
        assertThat(ids("auth_login_transaction")).isEqualTo(txAfter);
    }

    @Test
    void anExpiredSessionNotYetPastRetentionBecomesEligibleExactlyWhenItIs() {
        UUID s = session(NOW.minus(Duration.ofHours(24)).minusSeconds(899), null);   // expires at 24 h minus 1 s ago
        assertThat(cleanup(10, 10).run().sessionsDeleted()).isZero();
        HostedAuthCleanup later = new HostedAuthCleanup(MAINT, new OperationalClock(Clock.fixed(NOW.plusSeconds(1), ZoneOffset.UTC)), 10, 10);
        assertThat(later.run().sessionsDeleted()).isEqualTo(1);
        assertThat(ids("auth_session")).doesNotContain(s);
    }

    // ---- bounded batches ----------------------------------------------------------------------------------------------------

    @Test
    void batchesAreBoundedAndTheNextRunContinues() {
        for (int i = 0; i < 5; i++) session(NOW.minus(Duration.ofDays(10 + i)), null);
        HostedAuthCleanup.Result first = cleanup(2, 2).run();           // at most 2 x 2 sessions per run
        assertThat(first.sessionsDeleted()).isEqualTo(4);
        assertThat(first.transactionsDeleted()).as("transactions wait until every eligible session is gone").isZero();
        assertThat(first.complete()).isFalse();
        assertThat(count("auth_session")).isEqualTo(1);
        HostedAuthCleanup.Result second = cleanup(2, 2).run();
        assertThat(second.sessionsDeleted()).isEqualTo(1);
        assertThat(second.transactionsDeleted()).isEqualTo(4);         // bounded again: 5 transactions remain, 2 per batch, 2 batches max
        assertThat(second.complete()).isFalse();
        HostedAuthCleanup.Result third = cleanup(2, 2).run();
        assertThat(third.transactionsDeleted()).isEqualTo(1);
        assertThat(third.complete()).isTrue();
        assertThat(count("auth_login_transaction")).isZero();
        assertThatThrownBy(() -> new HostedAuthCleanup(MAINT, new OperationalClock(Clock.systemUTC()), 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HostedAuthCleanup(MAINT, new OperationalClock(Clock.systemUTC()), 1, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- privileges ---------------------------------------------------------------------------------------------------------

    @Test
    void theCleanupRoleHasOnlyTheNarrowGrantsAndTheRuntimeRoleStillCannotDelete() {
        session(NOW.minus(Duration.ofDays(10)), null);
        List<String> maintGrants = OWNER.queryForList("SELECT table_name || ':' || privilege_type FROM information_schema.role_table_grants WHERE grantee = 'hrpayroll_maint' ORDER BY 1", String.class);
        assertThat(maintGrants).containsExactly("auth_login_transaction:DELETE", "auth_login_transaction:SELECT", "auth_session:DELETE", "auth_session:SELECT");
        assertThat(OWNER.queryForObject("SELECT count(*) FROM information_schema.column_privileges WHERE grantee = 'hrpayroll_maint' AND privilege_type IN ('INSERT','UPDATE')", Long.class)).isZero();
        assertThat(OWNER.queryForObject("SELECT rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolinherit FROM pg_roles WHERE rolname = 'hrpayroll_maint'", Boolean.class)).isFalse();

        // Preserved tables: the maintenance role can neither read nor delete links, audit rows or accounts.
        for (String table : List.of("identity_link", "audit_event", "user_identity")) {
            assertThatThrownBy(() -> MAINT.queryForList("SELECT 1 FROM " + table)).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> MAINT.update("DELETE FROM " + table)).rootCause().hasMessageContaining("permission denied");
        }
        assertThatThrownBy(() -> MAINT.update("UPDATE auth_session SET revoked_at = now()")).rootCause().hasMessageContaining("permission denied");

        // The runtime role's grants are unchanged: its only DELETE grants are the two that predate hosted authentication (editable
        // holiday and leave-month rows), nothing on the hosted tables, links or audit rows, and no TRUNCATE anywhere.
        assertThat(OWNER.queryForList("SELECT DISTINCT table_name FROM information_schema.role_table_grants WHERE grantee = 'hrpayroll_app' AND privilege_type = 'DELETE'", String.class))
                .containsExactlyInAnyOrder("holiday", "leave_request_month");
        assertThat(OWNER.queryForList("SELECT table_name FROM information_schema.role_table_grants WHERE grantee = 'hrpayroll_app' AND privilege_type = 'TRUNCATE'", String.class)).isEmpty();
        for (String table : List.of("auth_session", "auth_login_transaction", "identity_link", "audit_event")) {
            assertThatThrownBy(() -> RUNTIME.update("DELETE FROM " + table)).rootCause().hasMessageContaining("permission denied");
        }
        assertThat(count("auth_session")).isEqualTo(1);
    }

    // ---- the one-shot command -----------------------------------------------------------------------------------------------

    @Test
    void theCleanupCommandRunsWebLessAsTheMaintenanceRoleOnlyAndRepeatsHarmlessly() {
        session(NOW.minus(Duration.ofDays(10)), null);
        UUID live = session(Instant.now().minus(Duration.ofMinutes(2)), null);        // the command uses the real clock: this one is live
        try (ConfigurableApplicationContext ctx = HostedTestSupport.startMaintenance(IntegrationTestBase.MAINT_ROLE, IntegrationTestBase.MAINT_PASSWORD, Map.of(), "hosted", "maintenance")) {
            assertThat(ctx).isNotInstanceOf(WebApplicationContext.class);
            assertThat(ctx.getBeanNamesForType(org.springframework.security.web.SecurityFilterChain.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(com.portfolio.hrpayroll.hostedauth.HostedLoginService.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(com.portfolio.hrpayroll.hostedauth.HostedProvisioning.class)).isEmpty();
            HostedCleanupCommand cmd = ctx.getBean(HostedCleanupCommand.class);
            assertThat(cmd.getExitCode()).isZero();
            assertThat(cmd.outcome()).isEqualTo("command=cleanup sessions=1 transactions=1 batches=2 complete=true");
        }
        assertThat(ids("auth_session")).containsExactly(live);
        try (ConfigurableApplicationContext ctx = HostedTestSupport.startMaintenance(IntegrationTestBase.MAINT_ROLE, IntegrationTestBase.MAINT_PASSWORD, Map.of(), "hosted", "maintenance")) {
            assertThat(ctx.getBean(HostedCleanupCommand.class).outcome()).isEqualTo("command=cleanup sessions=0 transactions=0 batches=0 complete=true");
        }
        assertThat(ids("auth_session")).containsExactly(live);
    }

    @Test
    void theCleanupCommandRefusesAnyOtherRoleAndAnyOtherProfileMix() {
        session(NOW.minus(Duration.ofDays(10)), null);
        for (String[] creds : new String[][] {{IntegrationTestBase.RUNTIME_ROLE, IntegrationTestBase.RUNTIME_PASSWORD}}) {
            try (ConfigurableApplicationContext ctx = HostedTestSupport.startMaintenance(creds[0], creds[1], Map.of(), "hosted", "maintenance")) {
                HostedCleanupCommand cmd = ctx.getBean(HostedCleanupCommand.class);
                assertThat(cmd.getExitCode()).isEqualTo(2);
                assertThat(cmd.outcome()).isEqualTo("command=cleanup refused reason=NOT_MAINTENANCE_ROLE");
            }
        }
        assertThat(count("auth_session")).isEqualTo(1);
        for (String[] profiles : new String[][] {{"maintenance"}, {"local", "maintenance"}, {"hosted", "operator", "maintenance"}}) {
            Throwable failure = null;
            try (ConfigurableApplicationContext ignored = HostedTestSupport.startMaintenance(IntegrationTestBase.MAINT_ROLE, IntegrationTestBase.MAINT_PASSWORD,
                    Map.of("app.auth.local.jwt-secret", IntegrationTestBase.TEST_SECRET), profiles)) {
                // must not start
            } catch (Throwable t) {
                failure = t;
            }
            assertThat(failure).as(String.join("+", profiles)).isNotNull();
            assertThat(HostedTestSupport.failureText(failure)).contains("Refusing to start");
        }
        Throwable bad = null;
        try (ConfigurableApplicationContext ignored = HostedTestSupport.startMaintenance(IntegrationTestBase.MAINT_ROLE, IntegrationTestBase.MAINT_PASSWORD,
                Map.of("app.hosted.cleanup.batch-size", "0"), "hosted", "maintenance")) {
        } catch (Throwable t) {
            bad = t;
        }
        assertThat(bad).isNotNull();
        assertThat(count("auth_session")).isEqualTo(1);
    }
}
