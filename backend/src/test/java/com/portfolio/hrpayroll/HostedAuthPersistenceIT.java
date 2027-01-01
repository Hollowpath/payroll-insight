package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkStore;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.OpaqueValue;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.identity.Role;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

/**
 * Hosted-auth persistence (V15) against real PostgreSQL, as the restricted runtime role, with a controlled clock. Proves the
 * database invariants only: nothing here starts hosted mode, calls a provider or touches a browser.
 */
class HostedAuthPersistenceIT extends IntegrationTestBase {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final Instant T0 = Instant.parse("2026-12-03T09:00:00Z");

    /** A clock the test moves by hand. */
    static final class TestClock extends Clock {
        private volatile Instant now = T0;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void set(Instant t) { now = t; }
        void advance(Duration d) { now = now.plus(d); }
    }

    TestClock clock;
    IdentityLinkStore links;
    LoginTransactionStore transactions;
    SessionStore sessions;
    UUID accountA;
    UUID accountB;
    UUID officerAccount;

    @BeforeEach
    void setUp() {
        OWNER_JDBC.execute("TRUNCATE auth_session, auth_login_transaction, identity_link CASCADE");
        clock = new TestClock();
        OperationalClock operational = new OperationalClock(clock);
        links = new IdentityLinkStore(jdbc, operational);
        transactions = new LoginTransactionStore(jdbc, operational);
        sessions = new SessionStore(jdbc, operational);
        Accounts acc = seedAccounts();
        accountA = identityId(acc.employeeAEmail());
        accountB = identityId(acc.employeeBEmail());
        officerAccount = identityId(acc.officerEmail());
    }

    UUID identityId(String email) {
        return OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, email);
    }

    /** The binder half of the test sessions' credentials; what is returned as a "cookie" here is the proof half. */
    static final String BINDER = "test-binder";

    /** Starts and consumes a transaction, returning its id. */
    UUID consumedTransaction() {
        LoginTransactionStore.Started s = transactions.start("/home", OpaqueValue.generate(), HostedTestSupport.ATTEMPT);
        return transactions.consume(s.rawState(), s.rawBinder()).orElseThrow().id();
    }

    /** A linked account with a live session; returns the raw cookie value. */
    String signedIn(UUID account, String subject, UUID[] linkOut) {
        UUID link = links.create(account, ISSUER, subject, null);
        if (linkOut != null) linkOut[0] = link;
        return sessions.issue(consumedTransaction(), link, BINDER, HostedTestSupport.ATTEMPT).orElseThrow();
    }

    static void assertRejected(Runnable r, String fragment) {
        // Spring wraps permission errors in a message that hides the cause, so match the full cause chain.
        assertThatThrownBy(r::run).isInstanceOf(DataAccessException.class).satisfies(e -> {
            StringBuilder all = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) all.append(t.getMessage()).append(' ');
            assertThat(all.toString()).contains(fragment);
        });
    }

    // ---- hashes only ------------------------------------------------------------------------------------------------

    @Test
    void onlyHashesOfTheOpaqueValuesAreStored() {
        LoginTransactionStore.Started s = transactions.start("/home", OpaqueValue.generate(), HostedTestSupport.ATTEMPT);
        UUID tx = transactions.consume(s.rawState(), s.rawBinder()).orElseThrow().id();
        String cookie = sessions.issue(tx, links.create(accountA, ISSUER, "sub-1", null), BINDER, HostedTestSupport.ATTEMPT).orElseThrow();

        var row = OWNER_JDBC.queryForMap("SELECT state_hash, binder_hash FROM auth_login_transaction WHERE id = ?", tx);
        assertThat(row.get("state_hash").toString().trim()).isEqualTo(OpaqueValue.hash(s.rawState()));
        assertThat(row.get("binder_hash").toString().trim()).isEqualTo(OpaqueValue.hash(s.rawBinder()));
        assertThat(OWNER_JDBC.queryForObject("SELECT token_hash FROM auth_session WHERE login_transaction_id = ?", String.class, tx).trim())
                .isEqualTo(SessionStore.tokenHash(BINDER, HostedTestSupport.ATTEMPT, cookie));
        // No raw value appears anywhere in the three tables' text.
        for (String raw : List.of(s.rawState(), s.rawBinder(), cookie)) {
            assertThat(OWNER_JDBC.queryForObject("SELECT (SELECT count(*) FROM auth_login_transaction t WHERE t::text LIKE '%' || ? || '%') "
                    + "+ (SELECT count(*) FROM auth_session x WHERE x::text LIKE '%' || ? || '%') "
                    + "+ (SELECT count(*) FROM identity_link l WHERE l::text LIKE '%' || ? || '%')", Long.class, raw, raw, raw)).isZero();
        }
        // The columns only accept a 64-character lowercase hex hash, so a raw value cannot be stored by mistake.
        // A raw opaque value is refused by the check; a raw state, which also carries the sign-in marker, is already too long for the column.
        for (var refused : Map.of(OpaqueValue.generate(), "ck_login_tx_state_hash", s.rawState(), "value too long").entrySet()) {
            assertRejected(() -> jdbc.update("INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at) "
                    + "VALUES (?, ?, ?, ?, '/x', ?, ?)", UUID.randomUUID(), refused.getKey(), OpaqueValue.hash("b"), "n".repeat(20),
                    ts(T0), ts(T0.plusSeconds(60))), refused.getValue());
        }
        assertThat(cookie).hasSize(43).doesNotMatch("^[0-9a-f]{64}$");
    }

    // ---- login transaction: consumed once ---------------------------------------------------------------------------

    @Test
    void aTransactionIsConsumedOnceAndOnlyWithItsOwnStateAndBinder() {
        LoginTransactionStore.Started s = transactions.start("/payroll", OpaqueValue.generate(), HostedTestSupport.ATTEMPT);
        LoginTransactionStore.Started other = transactions.start("/other", OpaqueValue.generate(), HostedTestSupport.ATTEMPT);

        assertThat(transactions.consume(s.rawState(), other.rawBinder())).isEmpty();      // right state, someone else's binder
        assertThat(transactions.consume(other.rawState(), s.rawBinder())).isEmpty();
        assertThat(transactions.consume("unknown", s.rawBinder())).isEmpty();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL", Long.class)).isZero();

        Optional<LoginTransactionStore.Consumed> first = transactions.consume(s.rawState(), s.rawBinder());
        assertThat(first).isPresent();
        assertThat(first.get().returnPath()).isEqualTo("/payroll");
        assertThat(first.get().nonce()).isEqualTo(s.nonce());
        assertThat(transactions.consume(s.rawState(), s.rawBinder())).isEmpty();           // replay
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL", Long.class)).isEqualTo(1);
    }

    @Test
    void aTransactionExpiresAfterTenMinutesWithAControlledClock() {
        LoginTransactionStore.Started beforeEdge = transactions.start("/a", OpaqueValue.generate(), HostedTestSupport.ATTEMPT);
        LoginTransactionStore.Started atEdge = transactions.start("/b", OpaqueValue.generate(), HostedTestSupport.ATTEMPT);
        clock.set(T0.plus(LoginTransactionStore.LIFETIME).minusSeconds(1));
        assertThat(transactions.consume(beforeEdge.rawState(), beforeEdge.rawBinder())).isPresent();   // 9:59 old
        clock.set(T0.plus(LoginTransactionStore.LIFETIME));
        assertThat(transactions.consume(atEdge.rawState(), atEdge.rawBinder())).isEmpty();             // exactly 10:00 is expired
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL", Long.class)).isEqualTo(1);
    }

    @Test
    void concurrentCallbacksConsumeATransactionExactlyOnce() throws Exception {
        LoginTransactionStore.Started s = transactions.start("/home", OpaqueValue.generate(), HostedTestSupport.ATTEMPT);
        List<Optional<LoginTransactionStore.Consumed>> results = runConcurrently(20, () -> transactions.consume(s.rawState(), s.rawBinder()));
        assertThat(results.stream().filter(Optional::isPresent).count()).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL", Long.class)).isEqualTo(1);
    }

    // ---- session: one per transaction -------------------------------------------------------------------------------

    @Test
    void aTransactionCanIssueOnlyOneSession() {
        UUID link = links.create(accountA, ISSUER, "sub-1", null);
        UUID tx = consumedTransaction();
        assertThat(sessions.issue(tx, link, BINDER, HostedTestSupport.ATTEMPT)).isPresent();
        assertThat(sessions.issue(tx, link, BINDER, HostedTestSupport.ATTEMPT)).isEmpty();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session WHERE login_transaction_id = ?", Long.class, tx)).isEqualTo(1);
        // The unique index is the backstop even if the store logic were wrong: a direct insert is refused.
        assertThatThrownBy(() -> OWNER_JDBC.update("INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, "
                + "login_transaction_id, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), OpaqueValue.hash("z"),
                accountA, link, tx, ts(T0), ts(T0.plus(SessionStore.ABSOLUTE)))).isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_auth_session_transaction");
    }

    @Test
    void concurrentIssuanceForOneTransactionYieldsOneSession() throws Exception {
        UUID link = links.create(accountA, ISSUER, "sub-1", null);
        UUID tx = consumedTransaction();
        List<Optional<String>> results = runConcurrently(20, () -> sessions.issue(tx, link, BINDER, HostedTestSupport.ATTEMPT));
        assertThat(results.stream().filter(Optional::isPresent).count()).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session WHERE login_transaction_id = ?", Long.class, tx)).isEqualTo(1);
    }

    @Test
    void aSessionNeedsAConsumedTransactionAndAnActiveLinkOfTheSameAccount() {
        UUID link = links.create(accountA, ISSUER, "sub-1", null);
        LoginTransactionStore.Started unconsumed = transactions.start("/home", OpaqueValue.generate(), HostedTestSupport.ATTEMPT);
        UUID unconsumedId = OWNER_JDBC.queryForObject("SELECT id FROM auth_login_transaction WHERE state_hash = ?", UUID.class,
                OpaqueValue.hash(unconsumed.rawState()));
        assertRejected(() -> sessions.issue(unconsumedId, link, BINDER, HostedTestSupport.ATTEMPT), "consumed login transaction");

        // A link of another account cannot be paired with this account (insert guard, with the composite foreign key behind it).
        UUID linkB = links.create(accountB, ISSUER, "sub-2", null);
        assertThatThrownBy(() -> OWNER_JDBC.update("INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, "
                + "login_transaction_id, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), OpaqueValue.hash("q"),
                accountA, linkB, consumedTransaction(), ts(T0), ts(T0.plus(SessionStore.ABSOLUTE))))
                .hasMessageContaining("active identity link");   // the insert guard fires before the composite FK, which backs it up

        // The store refuses a revoked link and an inactive account.
        links.revoke(linkB, null, "test");
        assertThat(sessions.issue(consumedTransaction(), linkB, BINDER, HostedTestSupport.ATTEMPT)).isEmpty();
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", accountA);
        assertThat(sessions.issue(consumedTransaction(), link, BINDER, HostedTestSupport.ATTEMPT)).isEmpty();
    }

    @Test
    void theSessionLifetimeIsAtMostEightHoursAndPositiveByTheDatabase() {
        UUID link = links.create(accountA, ISSUER, "sub-1", null);
        UUID tx = consumedTransaction();
        assertRejected(() -> jdbc.update("INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, "
                + "created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), OpaqueValue.hash("a"), accountA, link, tx,
                ts(T0), ts(T0.plus(Duration.ofHours(8)).plusSeconds(1))), "ck_auth_session_lifetime");
        assertRejected(() -> jdbc.update("INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, "
                + "created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), OpaqueValue.hash("a0"), accountA, link, tx,
                ts(T0), ts(T0)), "ck_auth_session_lifetime");
        assertRejected(() -> jdbc.update("INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, "
                + "expires_at) VALUES (?, ?, ?, ?, '/x', ?, ?)", UUID.randomUUID(), OpaqueValue.hash("s"), OpaqueValue.hash("b"),
                "n".repeat(20), ts(T0), ts(T0.plus(Duration.ofMinutes(11)))), "ck_login_tx_lifetime");
        assertRejected(() -> jdbc.update("INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, "
                + "expires_at) VALUES (?, ?, ?, ?, '//evil.example', ?, ?)", UUID.randomUUID(), OpaqueValue.hash("s2"), OpaqueValue.hash("b2"),
                "n".repeat(20), ts(T0), ts(T0.plus(Duration.ofMinutes(5)))), "ck_login_tx_return_path");
    }

    // ---- V16: issuance deadline after consumed_at ---------------------------------------------------------------------

    @Test
    void aSessionCanBeIssuedOnlyWithinFifteenSecondsOfTheConsume() {
        UUID link = links.create(accountA, ISSUER, "sub-1", null);
        UUID onTime = consumedTransaction();
        clock.advance(SessionStore.ISSUE_DEADLINE);                                        // exactly at the deadline is still allowed
        assertThat(sessions.issue(onTime, link, BINDER, HostedTestSupport.ATTEMPT)).isPresent();
        UUID late = consumedTransaction();
        clock.advance(SessionStore.ISSUE_DEADLINE.plusMillis(1));
        assertThat(sessions.issue(late, link, BINDER, HostedTestSupport.ATTEMPT)).isEmpty();                                  // the store refuses without an error
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session WHERE login_transaction_id = ?", Long.class, late)).isZero();
        // The database backstop: even a direct insert past the deadline (or before the consume) is refused.
        Instant consumedAt = OWNER_JDBC.queryForObject("SELECT consumed_at FROM auth_login_transaction WHERE id = ?", OffsetDateTime.class, late).toInstant();
        for (Instant created : List.of(consumedAt.plus(SessionStore.ISSUE_DEADLINE).plusMillis(1), consumedAt.minusMillis(1))) {
            assertThatThrownBy(() -> OWNER_JDBC.update("INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, "
                    + "created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), OpaqueValue.hash("late" + created), accountA, link, late,
                    ts(created), ts(created.plus(SessionStore.ABSOLUTE)))).hasMessageContaining("within 15 seconds");
        }
    }

    // ---- lookup: who can authorize a request ------------------------------------------------------------------------

    @Test
    void aLiveSessionResolvesToTheRoleFromTheDatabase() {
        String cookie = signedIn(accountA, "sub-1", null);
        SessionStore.Resolved r = sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER).orElseThrow();
        assertThat(r.userIdentityId()).isEqualTo(accountA);
        assertThat(r.role()).isEqualTo(Role.EMPLOYEE);
        assertThat(r.employeeId()).isNotNull();
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, "not-a-cookie", ISSUER)).isEmpty();
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, "https://other.example.invalid/pool")).isEmpty();   // a link from another issuer is inert
    }

    @Test
    void theSessionEndsThirtyMinutesAfterTheLastActivityAndEightHoursAfterSignInWhicheverComesFirst() {
        String cookie = signedIn(accountA, "sub-1", null);
        UUID id = sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER).orElseThrow().sessionId();
        assertThat(OWNER_JDBC.queryForObject("SELECT expires_at = created_at + interval '8 hours' AND last_seen_at = created_at FROM auth_session", Boolean.class)).isTrue();
        clock.set(T0.plus(Duration.ofMinutes(29)).plusSeconds(59));
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).as("29:59 with no activity").isPresent();      // resolving alone is not activity
        clock.set(T0.plus(Duration.ofMinutes(30)));
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).as("30:00 with no activity: idle").isEmpty();
        assertThat(sessions.isLive(id, accountA, ISSUER)).isFalse();

        clock.set(T0.plus(Duration.ofMinutes(20)));
        assertThat(sessions.touch(id)).isTrue();                                                  // activity at 20:00 ...
        clock.set(T0.plus(Duration.ofMinutes(49)).plusSeconds(59));
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).as("49:59").isPresent();
        clock.set(T0.plus(Duration.ofMinutes(50)));
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).as("50:00 = 20:00 + 30 minutes").isEmpty();

        // The absolute end never moves: activity every 20 minutes keeps it going until exactly 8 hours.
        String long_ = sessions.issue(consumedTransaction(), OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ?", UUID.class, accountA), BINDER, HostedTestSupport.ATTEMPT).orElseThrow();
        UUID longId = sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, long_, ISSUER).orElseThrow().sessionId();
        Instant start = clock.instant();
        for (int m = 20; m < 480; m += 20) {
            clock.set(start.plus(Duration.ofMinutes(m)));
            assertThat(sessions.touch(longId)).as("activity at " + m).isTrue();
            assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, long_, ISSUER)).isPresent();
        }
        clock.set(start.plus(Duration.ofHours(8)).minusSeconds(1));
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, long_, ISSUER)).isPresent();
        clock.set(start.plus(Duration.ofHours(8)));
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, long_, ISSUER)).as("exactly 8 hours").isEmpty();
        assertThat(sessions.touch(longId)).isFalse();
        assertThat(OWNER_JDBC.queryForObject("SELECT expires_at = created_at + interval '8 hours' FROM auth_session WHERE id = ?", Boolean.class, longId)).isTrue();
    }

    @Test
    void logoutRevokesServerSideSoACopiedCookieFails() {
        String cookie = signedIn(accountA, "sub-1", null);
        String second = sessions.issue(consumedTransaction(), OWNER_JDBC.queryForObject(
                "SELECT id FROM identity_link WHERE subject = 'sub-1'", UUID.class), BINDER, HostedTestSupport.ATTEMPT).orElseThrow();
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).isPresent();
        assertThat(sessions.revoke(BINDER, HostedTestSupport.ATTEMPT, cookie, "LOGOUT")).isTrue();
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).isEmpty();              // the copy of the cookie is useless
        assertThat(sessions.revoke(BINDER, HostedTestSupport.ATTEMPT, cookie, "LOGOUT")).isFalse();             // idempotent
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, second, ISSUER)).isPresent();            // another session of the account is untouched
        // Revoked stays revoked: the revocation columns cannot be cleared or rewritten.
        assertRejected(() -> jdbc.update("UPDATE auth_session SET revoked_at = NULL, revoked_reason = NULL WHERE token_hash = ?",
                SessionStore.tokenHash(BINDER, HostedTestSupport.ATTEMPT, cookie)), "revoked session is immutable");
        assertRejected(() -> jdbc.update("UPDATE auth_session SET revoked_reason = 'OPERATOR' WHERE token_hash = ?",
                SessionStore.tokenHash(BINDER, HostedTestSupport.ATTEMPT, cookie)), "revoked session is immutable");
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).isEmpty();
    }

    @Test
    void aRevokedLinkAuthorizesNothingEvenIfItsSessionsWereNotMarked() {
        UUID[] link = new UUID[1];
        String cookie = signedIn(accountA, "sub-1", link);
        // Revoke the link behind the store's back, so no session is marked: the lookup itself must refuse.
        OWNER_JDBC.update("UPDATE identity_link SET status = 'REVOKED', revoked_at = ?, revoke_reason = 'test' WHERE id = ?", ts(T0), link[0]);
        assertThat(OWNER_JDBC.queryForObject("SELECT revoked_at IS NULL FROM auth_session", Boolean.class)).isTrue();
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).isEmpty();
    }

    @Test
    void revokingALinkMarksItsSessionsAndASupersedingLinkDoesNotRevivethem() {
        // An Officer account: revoked Employee access is final (V23), so linking again is only possible for the other roles.
        UUID[] old = new UUID[1];
        String oldCookie = signedIn(officerAccount, "sub-1", old);
        assertThat(links.revoke(old[0], null, "re-link")).isTrue();
        assertThat(links.revoke(old[0], null, "again")).isFalse();
        assertThat(OWNER_JDBC.queryForObject("SELECT revoked_reason FROM auth_session", String.class)).isEqualTo("LINK_REVOKED");
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, oldCookie, ISSUER)).isEmpty();

        // The same subject is linked again (a new link id) and signs in: the old session still fails, the new one works.
        UUID[] fresh = new UUID[1];
        String newCookie = signedIn(officerAccount, "sub-1", fresh);
        assertThat(fresh[0]).isNotEqualTo(old[0]);
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, newCookie, ISSUER)).isPresent();
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, oldCookie, ISSUER)).isEmpty();
        // Superseded without the store: even a LIVE old session row cannot authorize once its link is not the active one.
        OWNER_JDBC.update("UPDATE identity_link SET status = 'REVOKED', revoked_at = ?, revoke_reason = 'x' WHERE id = ?", ts(T0), fresh[0]);
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, newCookie, ISSUER)).isEmpty();
    }

    @Test
    void aDeactivatedAccountAuthorizesNothing() {
        String cookie = signedIn(accountA, "sub-1", null);
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", accountA);
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).isEmpty();
        // Accepted and bounded by the absolute expiry (design 12.2): reactivation inside the session's lifetime makes it work again.
        OWNER_JDBC.update("UPDATE user_identity SET active = true WHERE id = ?", accountA);
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).isPresent();
    }

    @Test
    void linkUniquenessAndHistoryRulesHold() {
        UUID first = links.create(accountA, ISSUER, "sub-1", null);
        assertThatThrownBy(() -> links.create(accountB, ISSUER, "sub-1", null)).isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_identity_link_active_subject");                       // one account per subject
        assertThatThrownBy(() -> links.create(accountA, ISSUER, "sub-2", null)).isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_identity_link_active_account");                       // one subject per account
        links.revoke(first, null, "test");
        assertThat(links.create(accountB, ISSUER, "sub-1", null)).isNotNull();                  // a revoked subject can be linked again
        assertRejected(() -> OWNER_JDBC.update("UPDATE identity_link SET status = 'ACTIVE', revoked_at = NULL, revoke_reason = NULL WHERE id = ?",
                first), "revoked identity link is immutable");                                  // never revived
        assertRejected(() -> OWNER_JDBC.update("DELETE FROM identity_link WHERE id = ?", first), "never deleted");
        assertRejected(() -> jdbc.update("UPDATE identity_link SET subject = 'x' WHERE id = ?", first), "permission denied");
    }

    // ---- privileges -------------------------------------------------------------------------------------------------

    @Test
    void theRuntimeRoleCannotDeleteTruncateOrRewriteIdentityColumns() {
        UUID[] link = new UUID[1];
        String cookie = signedIn(accountA, "sub-1", link);
        for (String table : List.of("identity_link", "auth_login_transaction", "auth_session")) {
            assertRejected(() -> jdbc.update("DELETE FROM " + table), "permission denied");
            assertRejected(() -> jdbc.execute("TRUNCATE " + table + " CASCADE"), "permission denied");
        }
        assertRejected(() -> jdbc.update("UPDATE auth_session SET expires_at = expires_at + interval '1 hour'"), "permission denied");
        assertRejected(() -> jdbc.update("UPDATE auth_session SET token_hash = ?", OpaqueValue.hash("x")), "permission denied");
        assertRejected(() -> jdbc.update("UPDATE auth_login_transaction SET expires_at = expires_at + interval '1 minute'"), "permission denied");
        assertRejected(() -> jdbc.update("UPDATE auth_login_transaction SET state_hash = ?", OpaqueValue.hash("x")), "permission denied");
        assertRejected(() -> jdbc.update("UPDATE identity_link SET issuer = 'https://x.example.invalid'"), "permission denied");
        assertRejected(() -> jdbc.update("UPDATE identity_link SET created_at = created_at + interval '1 day'"), "permission denied");
        // A consumed transaction cannot be un-consumed (the column is writable, so the trigger is what stops it).
        assertRejected(() -> jdbc.update("UPDATE auth_login_transaction SET consumed_at = NULL"), "consumed login transaction is immutable");
        // The session rules and the data are intact.
        assertThat(sessions.resolve(BINDER, HostedTestSupport.ATTEMPT, cookie, ISSUER)).isPresent();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session", Long.class)).isEqualTo(1);
    }

    @Test
    void theV15GrantsMatchTheDesignExactly() {
        List<String> grants = OWNER_JDBC.queryForList("SELECT table_name || ':' || privilege_type FROM information_schema.role_table_grants "
                + "WHERE grantee = ? AND table_name IN ('identity_link', 'auth_login_transaction', 'auth_session') ORDER BY 1",
                String.class, RUNTIME_ROLE);
        assertThat(grants).containsExactly("auth_login_transaction:INSERT", "auth_login_transaction:SELECT",
                "auth_session:INSERT", "auth_session:SELECT", "identity_link:INSERT", "identity_link:SELECT");
        List<String> columnUpdates = OWNER_JDBC.queryForList("SELECT table_name || '.' || column_name FROM information_schema.column_privileges "
                + "WHERE grantee = ? AND privilege_type = 'UPDATE' AND table_name IN ('identity_link', 'auth_login_transaction', 'auth_session') "
                + "ORDER BY 1", String.class, RUNTIME_ROLE);
        assertThat(columnUpdates).containsExactly("auth_login_transaction.cancelled_at", "auth_login_transaction.consumed_at", "auth_session.last_seen_at", "auth_session.revoked_at",
                "auth_session.revoked_reason", "identity_link.revoke_reason", "identity_link.revoked_at", "identity_link.revoked_by",
                "identity_link.status");
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version IN ('1','2','3','4','5','6','7','8','9','10','11','12','13','14') "
                + "AND success", Long.class)).isEqualTo(14);
    }

    // ---- cleanup ordering (documents the constraint the later job must respect) ----------------------------------------

    @Test
    void aTransactionCannotBeDeletedWhileItsSessionExistsSoCleanupDeletesSessionsFirst() {
        UUID link = links.create(accountA, ISSUER, "sub-1", null);
        UUID tx = consumedTransaction();
        sessions.issue(tx, link, BINDER, HostedTestSupport.ATTEMPT).orElseThrow();
        assertThatThrownBy(() -> OWNER_JDBC.update("DELETE FROM auth_login_transaction WHERE id = ?", tx))
                .hasMessageContaining("auth_session_login_transaction_id_fkey");               // no cascade: wrong order is refused
        assertThatThrownBy(() -> OWNER_JDBC.update("DELETE FROM identity_link WHERE id = ?", link)).hasMessageContaining("never deleted");
        // Intended order: expired or revoked sessions, then transactions with no remaining session. Nothing live is touched.
        clock.set(T0.plus(Duration.ofHours(25)));
        LoginTransactionStore.Started stale = transactions.start("/stale", OpaqueValue.generate(), HostedTestSupport.ATTEMPT);
        OWNER_JDBC.update("DELETE FROM auth_session WHERE expires_at < ?", ts(T0.plus(Duration.ofHours(24))));
        int removed = OWNER_JDBC.update("DELETE FROM auth_login_transaction t WHERE t.expires_at < ? AND NOT EXISTS "
                + "(SELECT 1 FROM auth_session s WHERE s.login_transaction_id = t.id)", ts(T0.plus(Duration.ofHours(24))));
        assertThat(removed).isEqualTo(1);                                                       // the consumed one; the live stale one stays
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction", Long.class)).isEqualTo(1);
        assertThat(transactions.consume(stale.rawState(), stale.rawBinder())).isPresent();
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    static OffsetDateTime ts(Instant t) {
        return OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    /** Releases all callers at once and returns every result. */
    static <T> List<T> runConcurrently(int n, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch ready = new CountDownLatch(n);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return task.call();
                }));
            }
            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) out.add(f.get(60, TimeUnit.SECONDS));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }
}
