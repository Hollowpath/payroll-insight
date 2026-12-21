package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Admin link management through the HTTP API, limited to EMPLOYEE accounts (design section 3, H-7). The Admin and Payroll Officer
 * links are operator-only ({@link HostedProvisioning}); any attempt through here, by any role, is refused and audited as
 * IDENTITY_LINK_REFUSED, as is any attempt by a caller who is not the Admin. A successful change and its audit event are one
 * transaction. Audit summaries and logs carry a short subject fingerprint only, never the subject or the revoke reason text.
 * A plain class (not a bean); see {@link IdentityLinkStore}.
 */
public class EmployeeIdentityLinks {
    public enum Refusal { NOT_ADMIN, TARGET_NOT_EMPLOYEE }

    /** Thrown after the refusal has been audited (in its own committed transaction); the endpoint maps it to 403. */
    public static class Refused extends RuntimeException {
        private final Refusal refusal;
        Refused(Refusal refusal) {
            super("Identity link action refused.");
            this.refusal = refusal;
        }
        public Refusal refusal() { return refusal; }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final IdentityLinkStore links;
    private final String issuer;

    public EmployeeIdentityLinks(JdbcTemplate jdbc, TransactionTemplate tx, AuditService audit, IdentityLinkStore links, String issuer) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.links = links;
        this.issuer = issuer;
    }

    public void link(AppPrincipal caller, UUID account, String subject) {
        requireAdminAndEmployeeTarget(caller, account, "LINK");
        if (!SubjectFingerprint.validSubject(subject)) {
            throw new ValidationFailedException("subject", "Enter the subject exactly as the provider console shows it.");
        }
        try {
            tx.executeWithoutResult(s -> {
                Boolean ok = jdbc.queryForObject("SELECT active FROM user_identity WHERE id = ? AND role = 'EMPLOYEE' FOR UPDATE", Boolean.class, account);
                if (!Boolean.TRUE.equals(ok)) throw new ConflictException("That account is not active.");
                if (links.hasFinalRevocation(account)) {
                    throw new ConflictException("Access for this account was revoked and cannot be restored here.");   // revocation is final
                }
                if (jdbc.queryForObject("SELECT count(*) FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'", Long.class, account) > 0) {
                    throw new ConflictException("That account already has a sign-in link.");
                }
                UUID linkId = links.create(account, issuer, subject, caller.userId());   // the unique indexes decide a race
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("linkId", linkId.toString());
                summary.put("subjectFingerprint", SubjectFingerprint.of(issuer, subject));
                audit.record(caller.asActor(), "IDENTITY_LINK_CREATED", "USER_IDENTITY", account, summary);
            });
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("That sign-in identity is already linked.");    // names neither the subject nor the other account
        }
    }

    public void revoke(AppPrincipal caller, UUID account, String reason) {
        requireAdminAndEmployeeTarget(caller, account, "REVOKE");
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.isEmpty() || trimmed.length() > 200) {
            throw new ValidationFailedException("reason", "Enter a reason of at most 200 characters.");
        }
        tx.executeWithoutResult(s -> {
            Map<String, Object> link = jdbc.queryForList("SELECT id, subject FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE' FOR UPDATE", account)
                    .stream().findFirst().orElseThrow(() -> new NotFoundException("No active link."));
            UUID linkId = (UUID) link.get("id");
            if (!links.revoke(linkId, caller.userId(), trimmed)) throw new ConflictException("The link was already revoked.");
            Map<String, Object> summary = new LinkedHashMap<>();        // the reason lives on the link row, not in the audit summary
            summary.put("linkId", linkId.toString());
            summary.put("subjectFingerprint", SubjectFingerprint.of(issuer, (String) link.get("subject")));
            audit.record(caller.asActor(), "IDENTITY_LINK_REVOKED", "USER_IDENTITY", account, summary);
        });
    }

    /** Refuses (after auditing the refusal) unless the caller is the Admin and the target is an existing EMPLOYEE account. */
    private void requireAdminAndEmployeeTarget(AppPrincipal caller, UUID account, String action) {
        if (caller.role() != Role.ADMIN) refuse(caller, account, action, Refusal.NOT_ADMIN);       // before any lookup: nothing about the target leaks
        String role = jdbc.query("SELECT role FROM user_identity WHERE id = ?", (rs, n) -> rs.getString("role"), account).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("No such account."));
        if (!Role.EMPLOYEE.name().equals(role)) refuse(caller, account, action, Refusal.TARGET_NOT_EMPLOYEE);
    }

    private void refuse(AppPrincipal caller, UUID account, String action, Refusal why) {
        Actor actor = caller.asActor();
        tx.executeWithoutResult(s -> audit.record(actor, "IDENTITY_LINK_REFUSED", "USER_IDENTITY", account,
                Map.of("action", action, "reason", why.name())));
        throw new Refused(why);
    }
}
