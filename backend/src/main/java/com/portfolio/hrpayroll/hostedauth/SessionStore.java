package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.identity.Role;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Server-side sessions behind an opaque cookie. A plain class (not a bean); see {@link IdentityLinkStore}. */
public class SessionStore {
    /** A session ends after this long without activity. */
    public static final Duration IDLE = Duration.ofMinutes(30);
    /** A session ends this long after sign-in whatever the activity; fixed when it is issued and never extended. */
    public static final Duration ABSOLUTE = Duration.ofHours(8);
    /** Activity is recorded at most this often per session, so a burst of requests is one write. */
    public static final Duration TOUCH_INTERVAL = Duration.ofSeconds(60);
    /** A session must be issued within this long of its transaction being consumed (V16 enforces the same 15 s in the database). */
    public static final Duration ISSUE_DEADLINE = Duration.ofSeconds(15);

    /** When a session ends: it is over at the earlier of the idle end (last activity + {@link #IDLE}) and the absolute end. */
    public record Timing(OffsetDateTime idleExpiresAt, OffsetDateTime absoluteExpiresAt, OffsetDateTime serverTime) {}

    /** The authenticated principal, built from the database only. */
    public record Resolved(UUID sessionId, UUID userIdentityId, UUID identityLinkId, Role role, UUID employeeId) {}

    /** A known session cookie, live or dead: its hash, when the sign-in that produced it started, and whose it is. */
    public record Ranked(String tokenHash, Instant startedAt, UUID sessionId, UUID userIdentityId, UUID identityLinkId) {
        public Ranked(String tokenHash, Instant startedAt) {
            this(tokenHash, startedAt, null, null, null);
        }
    }

    /** A session a sign-out revoked: what its audit event needs. */
    public record Revoked(UUID sessionId, UUID userIdentityId, Role role) {}

    private final JdbcTemplate jdbc;
    private final OperationalClock clock;

    public SessionStore(JdbcTemplate jdbc, OperationalClock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Issues the one session a consumed transaction may produce, for an ACTIVE link of an active account (all checked in the
     * same statement). Returns the raw cookie value, or empty if the transaction already has a session or the issuance deadline has passed, or the
     * link or account is not usable. A transaction that was never consumed is refused by the database (an exception).
     */
    public Optional<String> issue(UUID loginTransactionId, UUID identityLinkId) {
        String raw = OpaqueValue.generate();
        OffsetDateTime now = utcNow();
        int rows = jdbc.update("""
                INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, created_at, expires_at, last_seen_at)
                SELECT ?, ?, l.user_identity_id, l.id, ?, ?, ?, ?
                FROM identity_link l JOIN user_identity u ON u.id = l.user_identity_id
                WHERE l.id = ? AND l.status = 'ACTIVE' AND u.active
                  AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM auth_login_transaction t
                                  WHERE t.id = ? AND t.consumed_at IS NOT NULL AND ? > t.consumed_at + make_interval(secs => ?))
                ON CONFLICT (login_transaction_id) DO NOTHING""",
                UUID.randomUUID(), OpaqueValue.hash(raw), loginTransactionId, now, now.plus(ABSOLUTE), now, identityLinkId, loginTransactionId, now, (double) ISSUE_DEADLINE.toSeconds());
        return rows == 1 ? Optional.of(raw) : Optional.empty();
    }

    /**
     * Which of these cookie values are sessions, ordered newest first by when the sign-in STARTED (login transaction time, then session time,
     * then id). Revoked, expired and suspended sessions are included on purpose: a dead newest session must still outrank an older live one.
     * This authenticates nothing; see {@link #resolve}. One query. Rows are deleted only long after the cookie's own lifetime
     * ({@link HostedAuthCleanup#RETENTION} is longer than {@link #ABSOLUTE}).
     */
    public List<Ranked> rank(List<String> rawCookies) {
        if (rawCookies.isEmpty()) return List.of();
        String marks = String.join(",", Collections.nCopies(rawCookies.size(), "?"));
        return jdbc.query("SELECT s.token_hash, t.created_at, s.id, s.user_identity_id, s.identity_link_id FROM auth_session s JOIN auth_login_transaction t ON t.id = s.login_transaction_id "
                        + "WHERE s.token_hash IN (" + marks + ") ORDER BY t.created_at DESC, s.created_at DESC, s.id DESC",
                (rs, n) -> new Ranked(rs.getString("token_hash"), rs.getObject("created_at", OffsetDateTime.class).toInstant(), rs.getObject("id", UUID.class),
                        rs.getObject("user_identity_id", UUID.class), rs.getObject("identity_link_id", UUID.class)),
                rawCookies.stream().map(OpaqueValue::hash).toArray());
    }

    /**
     * The per-request lookup. The request is authenticated only if the session is unrevoked and unexpired, its link is ACTIVE,
     * belongs to the session's account and was issued by the configured issuer, and the account is active and not suspended. Role and employee
     * id come from the account row, never from the cookie.
     */
    public Optional<Resolved> resolve(String rawCookie, String configuredIssuer) {
        List<Resolved> rows = jdbc.query("""
                SELECT s.id, s.user_identity_id, s.identity_link_id, u.role, u.employee_id
                FROM auth_session s
                JOIN identity_link l ON l.id = s.identity_link_id AND l.user_identity_id = s.user_identity_id
                JOIN user_identity u ON u.id = s.user_identity_id
                WHERE s.token_hash = ? AND s.revoked_at IS NULL AND s.expires_at > ? AND s.last_seen_at > ?
                  AND l.status = 'ACTIVE' AND l.issuer = ? AND u.active
                  AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)""",
                (rs, n) -> new Resolved(rs.getObject("id", UUID.class), rs.getObject("user_identity_id", UUID.class),
                        rs.getObject("identity_link_id", UUID.class), Role.valueOf(rs.getString("role")),
                        rs.getObject("employee_id", UUID.class)),
                OpaqueValue.hash(rawCookie), utcNow(), idleCutoff(), configuredIssuer);
        return rows.stream().findFirst();
    }

    /**
     * Whether this exact session is still live for this account: not revoked or expired, its link ACTIVE, the account active and not suspended.
     * Used to check that the session that started a step-up still stands when the step-up completes.
     */
    public boolean isLive(UUID sessionId, UUID accountId, String configuredIssuer) {
        return isLive(sessionId, accountId, configuredIssuer, false);
    }

    /**
     * As {@link #isLive}, and with {@code lock} the session row is share-locked until the surrounding transaction ends, so a concurrent logout,
     * suspension or revocation (an UPDATE of that row) waits for the transaction instead of slipping in between this check and what follows it.
     */
    public boolean isLive(UUID sessionId, UUID accountId, String configuredIssuer, boolean lock) {
        List<UUID> rows = jdbc.queryForList("""
                SELECT s.id FROM auth_session s
                JOIN identity_link l ON l.id = s.identity_link_id AND l.user_identity_id = s.user_identity_id
                JOIN user_identity u ON u.id = s.user_identity_id
                WHERE s.id = ? AND s.user_identity_id = ? AND s.revoked_at IS NULL AND s.expires_at > ? AND s.last_seen_at > ?
                  AND l.status = 'ACTIVE' AND l.issuer = ? AND u.active
                  AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)""" + (lock ? " FOR SHARE OF s" : ""),
                UUID.class, sessionId, accountId, utcNow(), idleCutoff(), configuredIssuer);
        return rows.size() == 1;
    }

    /**
     * Records activity on a live session: one conditional UPDATE, so it cannot revive anything. It changes a row only if the session is still
     * unrevoked, before its absolute end and inside its idle window at the moment the row is locked and re-read, so a logout, suspension or expiry that
     * wins a race leaves it untouched (zero rows), and a late or repeated call with an earlier time can never move last_seen_at backwards (the database
     * guard also refuses that). Throttled: nothing is written if activity was recorded less than {@link #TOUCH_INTERVAL} ago. Never throws: a failure
     * to record activity must not fail the request that caused it.
     *
     * @return whether a row was updated
     */
    public boolean touch(UUID sessionId) {
        try {
            OffsetDateTime now = utcNow();
            return jdbc.update("""
                    UPDATE auth_session SET last_seen_at = ?
                    WHERE id = ? AND revoked_at IS NULL AND expires_at > ? AND last_seen_at > ? AND last_seen_at < ?""",
                    now, sessionId, now, idleCutoff(), now.minus(TOUCH_INTERVAL)) == 1;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The end times of a live session, or empty if it is revoked, expired or idle. Read only: asking never counts as activity. */
    public Optional<Timing> timing(UUID sessionId) {
        OffsetDateTime now = utcNow();
        List<Timing> rows = jdbc.query("""
                SELECT s.last_seen_at, s.expires_at FROM auth_session s
                WHERE s.id = ? AND s.revoked_at IS NULL AND s.expires_at > ? AND s.last_seen_at > ?""",
                (rs, n) -> {
                    OffsetDateTime seen = rs.getObject("last_seen_at", OffsetDateTime.class);
                    OffsetDateTime end = rs.getObject("expires_at", OffsetDateTime.class);
                    OffsetDateTime idle = seen.plus(IDLE);
                    return new Timing(idle, end, now);
                }, sessionId, now, idleCutoff());
        return rows.stream().findFirst();
    }

    private OffsetDateTime idleCutoff() {
        return utcNow().minus(IDLE);
    }

    /** Server-side revocation (logout). Idempotent: returns false if there was nothing live to revoke. */
    public boolean revoke(String rawCookie, String reason) {
        return jdbc.update("UPDATE auth_session SET revoked_at = ?, revoked_reason = ? WHERE token_hash = ? AND revoked_at IS NULL",
                utcNow(), reason, OpaqueValue.hash(rawCookie)) == 1;
    }

    /**
     * Sign-out while this binder's sign-in is between consuming its transaction and issuing: inserts an already revoked session for that
     * transaction, under the signing-out person's link, so the unique index on the transaction makes the later issuance insert nothing. No
     * cookie value exists for the row. Empty if there is no such transaction, it already has a session (or a concurrent issuance commits
     * one first; this waits for it), the issuance deadline is long past, or the link is not ACTIVE.
     */
    public Optional<Revoked> blockPendingForBinder(String rawBinder, UUID identityLinkId) {
        OffsetDateTime now = utcNow();
        return jdbc.query("""
                INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, created_at, expires_at, last_seen_at, revoked_at, revoked_reason)
                SELECT ?, ?, l.user_identity_id, l.id, t.id, t.consumed_at, t.consumed_at + make_interval(secs => ?), t.consumed_at, ?, 'LOGOUT'
                FROM auth_login_transaction t, identity_link l
                WHERE t.binder_hash = ? AND t.consumed_at > ? AND l.id = ? AND l.status = 'ACTIVE'
                ON CONFLICT (login_transaction_id) DO NOTHING
                RETURNING id, user_identity_id, (SELECT u.role FROM user_identity u WHERE u.id = auth_session.user_identity_id) AS role""",
                (rs, n) -> new Revoked(rs.getObject("id", UUID.class), rs.getObject("user_identity_id", UUID.class), Role.valueOf(rs.getString("role"))),
                UUID.randomUUID(), OpaqueValue.hash(OpaqueValue.generate()), (double) ABSOLUTE.toSeconds(), now, OpaqueValue.hash(rawBinder),
                now.minus(ISSUE_DEADLINE.multipliedBy(4)), identityLinkId).stream().findFirst();
    }

    /** Revokes (LOGOUT) the session behind this cookie if it is still live. */
    public Optional<Revoked> revokeLive(String rawCookie) {
        return revokeLiveWhere("s.token_hash = ?", OpaqueValue.hash(rawCookie)).stream().findFirst();
    }

    /** When the login transaction this binder cookie belongs to started, whether or not it has been used. */
    public Optional<Instant> startedAtForBinder(String rawBinder) {
        return jdbc.query("SELECT created_at FROM auth_login_transaction WHERE binder_hash = ? ORDER BY created_at DESC LIMIT 1",
                (rs, n) -> rs.getObject("created_at", OffsetDateTime.class).toInstant(), OpaqueValue.hash(rawBinder)).stream().findFirst();
    }

    /** Sign-out: marks the login transaction this binder belongs to as used, if nothing has used it, so it can never produce a session. */
    public boolean consumeForSignOut(String rawBinder) {
        return jdbc.update("UPDATE auth_login_transaction SET consumed_at = ? WHERE binder_hash = ? AND consumed_at IS NULL", utcNow(), OpaqueValue.hash(rawBinder)) > 0;
    }

    /** Revokes (LOGOUT) the live session produced by the login transaction this binder cookie belongs to, if there is one. */
    public List<Revoked> revokeLiveForBinder(String rawBinder) {
        return revokeLiveWhere("s.login_transaction_id IN (SELECT t.id FROM auth_login_transaction t WHERE t.binder_hash = ?)", OpaqueValue.hash(rawBinder));
    }

    private List<Revoked> revokeLiveWhere(String condition, String value) {
        OffsetDateTime now = utcNow();
        return jdbc.query("UPDATE auth_session s SET revoked_at = ?, revoked_reason = 'LOGOUT' FROM user_identity u WHERE u.id = s.user_identity_id AND "
                        + condition + " AND s.revoked_at IS NULL AND s.expires_at > ? AND s.last_seen_at > ? RETURNING s.id, s.user_identity_id, u.role",
                (rs, n) -> new Revoked(rs.getObject("id", UUID.class), rs.getObject("user_identity_id", UUID.class), Role.valueOf(rs.getString("role"))),
                now, value, now, now.minus(IDLE));
    }

    private OffsetDateTime utcNow() {
        return OffsetDateTime.ofInstant(now(), ZoneOffset.UTC);
    }

    /** The operational clock, at the precision the database keeps. */
    public Instant now() {
        return clock.clock().instant().truncatedTo(ChronoUnit.MICROS);
    }
}
