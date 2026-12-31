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

    /** A session a sign-out revoked: what its audit event needs. */
    public record Revoked(UUID sessionId, UUID userIdentityId, Role role) {}

    private final JdbcTemplate jdbc;
    private final OperationalClock clock;

    public SessionStore(JdbcTemplate jdbc, OperationalClock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** What a session is stored under: binder, attempt marker and proof, length-prefixed so no other triple encodes the same way. */
    public static String tokenHash(String rawBinder, String attempt, String rawProof) {
        return OpaqueValue.hash("hrp-session:v3:" + rawBinder.length() + ":" + rawBinder + attempt.length() + ":" + attempt + rawProof);
    }

    /**
     * Locks the transaction row until the surrounding database transaction ends and says whether it may still produce a session. A
     * cancellation locks the same row, so it either commits first (false here) or waits and then revokes what was issued.
     */
    public boolean lockForIssue(UUID loginTransactionId) {
        return jdbc.query("SELECT cancelled_at IS NULL AS open FROM auth_login_transaction WHERE id = ? FOR UPDATE",
                (rs, n) -> rs.getBoolean("open"), loginTransactionId).stream().findFirst().orElse(false);
    }

    /**
     * Issues the one session a consumed transaction may produce, for an ACTIVE link of an active account (all checked in the
     * same statement). Returns the raw proof value, or empty if the transaction already has a session, was cancelled, the issuance deadline has
     * passed, or the link or account is not usable. A transaction that was never consumed is refused by the database (an exception).
     */
    public Optional<String> issue(UUID loginTransactionId, UUID identityLinkId, String rawBinder, String attempt) {
        return issue(loginTransactionId, identityLinkId, rawBinder, attempt, null);
    }

    /**
     * As {@link #issue(UUID, UUID, String, String)}. With {@code capSessionId} (a step-up's initiating session) the new session ends no later than
     * that one does, so a step-up never outlives the sign-in secret, which it does not rewrite.
     */
    public Optional<String> issue(UUID loginTransactionId, UUID identityLinkId, String rawBinder, String attempt, UUID capSessionId) {
        String proof = OpaqueValue.generate();
        OffsetDateTime now = utcNow();
        int rows = jdbc.update("""
                INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, created_at, expires_at, last_seen_at)
                SELECT ?, ?, l.user_identity_id, l.id, ?, ?, LEAST(?, (SELECT c.expires_at FROM auth_session c WHERE c.id = ?)), ?
                FROM identity_link l JOIN user_identity u ON u.id = l.user_identity_id
                WHERE l.id = ? AND l.status = 'ACTIVE' AND u.active
                  AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM auth_login_transaction t
                                  WHERE t.id = ? AND (t.cancelled_at IS NOT NULL
                                        OR (t.consumed_at IS NOT NULL AND ? > t.consumed_at + make_interval(secs => ?))))
                ON CONFLICT (login_transaction_id) DO NOTHING""",
                UUID.randomUUID(), tokenHash(rawBinder, attempt, proof), loginTransactionId, now, now.plus(ABSOLUTE), capSessionId, now, identityLinkId, loginTransactionId, now,
                (double) ISSUE_DEADLINE.toSeconds());
        return rows == 1 ? Optional.of(proof) : Optional.empty();
    }

    /**
     * Of these token hashes, the one of the session created last (then by id), live or dead: a dead newest one must not give way to an
     * older live one. This authenticates nothing; see {@link #resolveHash}. One query.
     */
    public Optional<String> newest(List<String> tokenHashes) {
        if (tokenHashes.isEmpty()) return Optional.empty();
        String marks = String.join(",", Collections.nCopies(tokenHashes.size(), "?"));
        return jdbc.queryForList("SELECT token_hash FROM auth_session WHERE token_hash IN (" + marks + ") ORDER BY created_at DESC, id DESC LIMIT 1",
                String.class, tokenHashes.toArray()).stream().findFirst();
    }

    /**
     * The per-request lookup. The request is authenticated only if the session is unrevoked and unexpired, its sign-in was not cancelled, its
     * link is ACTIVE, belongs to the session's account and was issued by the configured issuer, and the account is active and not suspended.
     * Role and employee id come from the account row, never from the cookie.
     */
    public Optional<Resolved> resolve(String rawBinder, String attempt, String rawProof, String configuredIssuer) {
        return resolveHash(tokenHash(rawBinder, attempt, rawProof), configuredIssuer);
    }

    /** As {@link #resolve}, for a hash already computed (see {@link #newest}). */
    public Optional<Resolved> resolveHash(String tokenHash, String configuredIssuer) {
        List<Resolved> rows = jdbc.query("""
                SELECT s.id, s.user_identity_id, s.identity_link_id, u.role, u.employee_id
                FROM auth_session s
                JOIN auth_login_transaction t ON t.id = s.login_transaction_id
                JOIN identity_link l ON l.id = s.identity_link_id AND l.user_identity_id = s.user_identity_id
                JOIN user_identity u ON u.id = s.user_identity_id
                WHERE s.token_hash = ? AND s.revoked_at IS NULL AND s.expires_at > ? AND s.last_seen_at > ?
                  AND t.cancelled_at IS NULL AND l.status = 'ACTIVE' AND l.issuer = ? AND u.active
                  AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)""",
                (rs, n) -> new Resolved(rs.getObject("id", UUID.class), rs.getObject("user_identity_id", UUID.class),
                        rs.getObject("identity_link_id", UUID.class), Role.valueOf(rs.getString("role")),
                        rs.getObject("employee_id", UUID.class)),
                tokenHash, utcNow(), idleCutoff(), configuredIssuer);
        return rows.stream().findFirst();
    }

    /** The login transaction a session came from. */
    public Optional<UUID> transactionOf(UUID sessionId) {
        return jdbc.queryForList("SELECT login_transaction_id FROM auth_session WHERE id = ?", UUID.class, sessionId).stream().findFirst();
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
                JOIN auth_login_transaction t ON t.id = s.login_transaction_id
                JOIN identity_link l ON l.id = s.identity_link_id AND l.user_identity_id = s.user_identity_id
                JOIN user_identity u ON u.id = s.user_identity_id
                WHERE s.id = ? AND s.user_identity_id = ? AND s.revoked_at IS NULL AND s.expires_at > ? AND s.last_seen_at > ?
                  AND t.cancelled_at IS NULL AND l.status = 'ACTIVE' AND l.issuer = ? AND u.active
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
    public boolean revoke(String rawBinder, String attempt, String rawProof, String reason) {
        return jdbc.update("UPDATE auth_session SET revoked_at = ?, revoked_reason = ? WHERE token_hash = ? AND revoked_at IS NULL",
                utcNow(), reason, tokenHash(rawBinder, attempt, rawProof)) == 1;
    }

    /**
     * Cancels every login transaction of this binder, used or not, so none can produce a session; one nothing had used is also marked
     * consumed, which keeps it unusable to code older than cancelled_at. Rows are locked first, in id order (two cancellations cannot
     * deadlock), and an issuance holding one is waited for. Must run inside a database transaction.
     */
    public void cancelForBinder(String rawBinder) {
        String hash = OpaqueValue.hash(rawBinder);
        jdbc.queryForList("SELECT id FROM auth_login_transaction WHERE binder_hash = ? ORDER BY id FOR UPDATE", UUID.class, hash);
        OffsetDateTime now = utcNow();
        jdbc.update("UPDATE auth_login_transaction SET cancelled_at = GREATEST(?, created_at), consumed_at = COALESCE(consumed_at, GREATEST(?, created_at)) "
                + "WHERE binder_hash = ? AND cancelled_at IS NULL", now, now, hash);
    }

    /** Revokes (LOGOUT) the live sessions produced by the login transactions of this binder. */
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
