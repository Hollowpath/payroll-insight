package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.identity.Role;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Server-side sessions behind an opaque cookie. A plain class (not a bean); see {@link IdentityLinkStore}. */
public class SessionStore {
    public static final Duration LIFETIME = Duration.ofMinutes(15);
    /** A session must be issued within this long of its transaction being consumed (V16 enforces the same 15 s in the database). */
    public static final Duration ISSUE_DEADLINE = Duration.ofSeconds(15);

    /** The authenticated principal, built from the database only. */
    public record Resolved(UUID sessionId, UUID userIdentityId, UUID identityLinkId, Role role, UUID employeeId) {}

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
        OffsetDateTime now = now();
        int rows = jdbc.update("""
                INSERT INTO auth_session (id, token_hash, user_identity_id, identity_link_id, login_transaction_id, created_at, expires_at)
                SELECT ?, ?, l.user_identity_id, l.id, ?, ?, ?
                FROM identity_link l JOIN user_identity u ON u.id = l.user_identity_id
                WHERE l.id = ? AND l.status = 'ACTIVE' AND u.active
                  AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM auth_login_transaction t
                                  WHERE t.id = ? AND t.consumed_at IS NOT NULL AND ? > t.consumed_at + make_interval(secs => ?))
                ON CONFLICT (login_transaction_id) DO NOTHING""",
                UUID.randomUUID(), OpaqueValue.hash(raw), loginTransactionId, now, now.plus(LIFETIME), identityLinkId, loginTransactionId, now, (double) ISSUE_DEADLINE.toSeconds());
        return rows == 1 ? Optional.of(raw) : Optional.empty();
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
                WHERE s.token_hash = ? AND s.revoked_at IS NULL AND s.expires_at > ?
                  AND l.status = 'ACTIVE' AND l.issuer = ? AND u.active
                  AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)""",
                (rs, n) -> new Resolved(rs.getObject("id", UUID.class), rs.getObject("user_identity_id", UUID.class),
                        rs.getObject("identity_link_id", UUID.class), Role.valueOf(rs.getString("role")),
                        rs.getObject("employee_id", UUID.class)),
                OpaqueValue.hash(rawCookie), now(), configuredIssuer);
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
                WHERE s.id = ? AND s.user_identity_id = ? AND s.revoked_at IS NULL AND s.expires_at > ?
                  AND l.status = 'ACTIVE' AND l.issuer = ? AND u.active
                  AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)""" + (lock ? " FOR SHARE OF s" : ""),
                UUID.class, sessionId, accountId, now(), configuredIssuer);
        return rows.size() == 1;
    }

    /** Server-side revocation (logout). Idempotent: returns false if there was nothing live to revoke. */
    public boolean revoke(String rawCookie, String reason) {
        return jdbc.update("UPDATE auth_session SET revoked_at = ?, revoked_reason = ? WHERE token_hash = ? AND revoked_at IS NULL",
                now(), reason, OpaqueValue.hash(rawCookie)) == 1;
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.clock().instant(), ZoneOffset.UTC);
    }
}
