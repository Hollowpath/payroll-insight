package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.OperationalClock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Persistence for provider identity links. A plain class (not a bean): hosted startup stays disabled, and nothing wires this
 * into the application in this slice.
 */
public class IdentityLinkStore {
    private final JdbcTemplate jdbc;
    private final OperationalClock clock;

    public IdentityLinkStore(JdbcTemplate jdbc, OperationalClock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Creates an ACTIVE link. A second active link for the same (issuer, subject) or account violates a unique index. */
    public UUID create(UUID userIdentityId, String issuer, String subject, UUID createdBy) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO identity_link (id, user_identity_id, issuer, subject, status, created_at, created_by) "
                + "VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?)", id, userIdentityId, issuer, subject, now(), createdBy);
        return id;
    }

    /** The ACTIVE link for a provider identity, only if its account is active and not suspended. Empty for an unknown, revoked, suspended or inactive identity. */
    public java.util.Optional<UUID> findActive(String issuer, String subject) {
        return jdbc.query("SELECT l.id FROM identity_link l JOIN user_identity u ON u.id = l.user_identity_id "
                + "WHERE l.issuer = ? AND l.subject = ? AND l.status = 'ACTIVE' AND u.active"
                + " AND NOT EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL)",
                (rs, n) -> rs.getObject("id", UUID.class), issuer, subject).stream().findFirst();
    }

    /**
     * True when the account has a REVOKED link that was not an Admin's cancellation of a pending invitation: revoked Employee access is
     * final. The database enforces the same rule on insert (V23); this is for a clear refusal first.
     */
    public boolean hasFinalRevocation(UUID userIdentityId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM identity_link l WHERE l.user_identity_id = ? AND l.status = 'REVOKED' "
                + "AND NOT EXISTS (SELECT 1 FROM employee_invitation_cancellation c WHERE c.identity_link_id = l.id))", Boolean.class, userIdentityId));
    }

    /**
     * Revokes an ACTIVE link and, in the same statement, marks its live sessions LINK_REVOKED. The marking is hygiene; the
     * per-request lookup (SessionStore) is the authority. Returns false if the link was not active.
     */
    public boolean revoke(UUID linkId, UUID revokedBy, String reason) {
        OffsetDateTime now = now();
        Long revoked = jdbc.queryForObject("""
                WITH r AS (UPDATE identity_link SET status = 'REVOKED', revoked_at = ?, revoked_by = ?, revoke_reason = ?
                           WHERE id = ? AND status = 'ACTIVE' RETURNING id),
                     s AS (UPDATE auth_session SET revoked_at = ?, revoked_reason = 'LINK_REVOKED'
                           WHERE identity_link_id IN (SELECT id FROM r) AND revoked_at IS NULL)
                SELECT count(*) FROM r""", Long.class, now, revokedBy, reason, linkId, now);
        return revoked != null && revoked == 1;
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.clock().instant(), ZoneOffset.UTC);
    }

    /** The account a link belongs to (any status). */
    public java.util.Optional<UUID> accountOf(UUID linkId) {
        return jdbc.queryForList("SELECT user_identity_id FROM identity_link WHERE id = ?", UUID.class, linkId).stream().findFirst();
    }
}
