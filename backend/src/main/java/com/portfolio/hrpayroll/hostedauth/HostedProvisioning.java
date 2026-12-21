package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.hostedauth.ProvisioningRefused.Reason;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Operator-only provisioning of the first Admin and the Payroll Officer's link (design section 4): the only way these two links are
 * ever created. Not an HTTP endpoint; the one-shot operator command ({@link HostedOperatorCommand}) wraps it. Each run is one transaction containing every
 * write and its audit event, so a refusal or a failure leaves nothing behind. Re-running with the same inputs is a no-op.
 *
 * <p>Pending the owner's recovery decision (OQ-H-9) and deliberately NOT here: replacing or revoking the Admin's link (a lost Admin
 * sign-in), replacing the Officer's link. A run that would do either is refused.
 *
 * <p>Nothing here prints, logs or audits a subject or an email: audit rows carry the attestation and short fingerprints.
 */
public class HostedProvisioning {
    private static final Logger log = LoggerFactory.getLogger(HostedProvisioning.class);
    private static final Actor OPERATOR = Actor.system("HOSTED_OPERATOR");
    private static final Pattern EMAIL = Pattern.compile("[a-z0-9._%+-]{1,64}@[a-z0-9.-]{1,185}");

    public enum Result { CREATED, NO_CHANGE, REPLACED }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final IdentityLinkStore links;
    private final OperationalClock clock;
    private final String issuer;
    private final Set<String> evidenceCodes;

    public HostedProvisioning(JdbcTemplate jdbc, TransactionTemplate tx, AuditService audit, IdentityLinkStore links, OperationalClock clock,
                              String configuredIssuer, Set<String> allowedEvidenceCodes) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.links = links;
        this.clock = clock;
        this.issuer = configuredIssuer;
        this.evidenceCodes = Set.copyOf(allowedEvidenceCodes);
    }

    /** Creates the hosted Admin account (no password, no employee record) and its link. A repeat with the same subject is a no-op. */
    public Result provisionAdmin(String suppliedIssuer, String subject, String adminEmail, String displayName, Attestation attestation) {
        return guarded(() -> tx.execute(s -> doProvisionAdmin(suppliedIssuer, subject, adminEmail, displayName, attestation)));
    }

    /**
     * OWNER-ASSISTED ADMINISTRATOR RECOVERY. For an Administrator who can no longer sign in (the provider user was lost or recreated), replaces the
     * Administrator's sign-in link with a new provider subject, in ONE transaction (the deferred last-Administrator guard is satisfied because an
     * ACTIVE link exists at commit). Guarded:
     * <ul>
     *   <li>the full attestation (allow-listed evidence code, reference, explicit confirmation) as for every operator command;</li>
     *   <li>{@code currentFingerprint} must equal the fingerprint of the link being replaced: the operator proves which link they mean to replace,
     *       from an earlier audit line or the provider console, so a wrong or stale target is refused and changes nothing;</li>
     *   <li>the new subject must differ from the current one and not be linked anywhere (it is never an existing Employee's or the Officer's);</li>
     *   <li>the new login email must be valid and not belong to any other account; it becomes the Administrator's address (the owner chose it when
     *       creating the replacement provider user, so a lost mailbox is recoverable);</li>
     *   <li>the old link is revoked (so its sessions end), any open login-email change is cancelled, and one audit row records fingerprints only.</li>
     * </ul>
     * The Administrator account, its history and every audit row stay; only the sign-in identity changes.
     */
    public Result replaceAdminLink(String suppliedIssuer, String newSubject, String adminEmail, String currentFingerprint, Attestation attestation) {
        return guarded(() -> tx.execute(s -> doReplaceAdminLink(suppliedIssuer, newSubject, adminEmail, currentFingerprint, attestation)));
    }

    private Result doReplaceAdminLink(String suppliedIssuer, String newSubject, String adminEmail, String currentFingerprint, Attestation attestation) {
        attestation.requireComplete(evidenceCodes);
        requireIssuer(suppliedIssuer);
        String email = adminEmail == null ? "" : adminEmail.trim().toLowerCase(Locale.ROOT);
        if (!SubjectFingerprint.validSubject(newSubject) || !EMAIL.matcher(email).matches()
                || currentFingerprint == null || !currentFingerprint.matches("[0-9a-f]{12}")) {
            throw new ProvisioningRefused(Reason.INVALID_INPUT);
        }
        requireNoEvidenceOfLocalUse();
        UUID admin = activeAccount("ADMIN").orElseThrow(() -> new ProvisioningRefused(Reason.ADMIN_NOT_PROVISIONED));
        List<Map<String, Object>> active = jdbc.queryForList("SELECT id, subject FROM identity_link WHERE user_identity_id = ? AND issuer = ? AND status = 'ACTIVE' FOR UPDATE", admin, issuer);
        if (active.isEmpty()) throw new ProvisioningRefused(Reason.ADMIN_NOT_PROVISIONED);
        UUID oldLink = (UUID) active.get(0).get("id");
        String oldSubject = (String) active.get(0).get("subject");
        if (!SubjectFingerprint.of(issuer, oldSubject).equals(currentFingerprint)) throw new ProvisioningRefused(Reason.RECOVERY_TARGET_MISMATCH);
        if (oldSubject.equals(newSubject)) {
            // Already the new subject: only a matching email makes this the idempotent repeat of a finished recovery.
            throw new ProvisioningRefused(Reason.SAME_SUBJECT);
        }
        if (links.findActive(issuer, newSubject).isPresent()) throw new ProvisioningRefused(Reason.SUBJECT_IN_USE);
        Long taken = jdbc.queryForObject("SELECT count(*) FROM user_identity WHERE lower(email) = ? AND id <> ?", Long.class, email, admin);
        if (taken != null && taken > 0) throw new ProvisioningRefused(Reason.EMAIL_IN_USE);

        // One active link per account, so the old one ends first; the deferred last-Administrator guard is checked at commit, when the new one exists.
        if (!links.revoke(oldLink, null, "ADMIN_RECOVERY")) throw new ProvisioningRefused(Reason.RECOVERY_TARGET_MISMATCH);
        links.create(admin, issuer, newSubject, null);
        jdbc.update("UPDATE user_identity SET email = ? WHERE id = ?", email, admin);
        jdbc.update("UPDATE account_email_change SET state = 'CANCELLED', completed_at = ? WHERE user_identity_id = ? AND state IN ('REQUESTING', 'AWAITING_CODE', 'CONFIRMING')", now(), admin);
        Map<String, Object> summary = attestationSummary(attestation);
        summary.put("oldSubjectFingerprint", currentFingerprint);
        summary.put("newSubjectFingerprint", SubjectFingerprint.of(issuer, newSubject));
        audit.record(OPERATOR, "HOSTED_ADMIN_LINK_REPLACED", "USER_IDENTITY", admin, summary);
        log.info("hosted provisioning: admin link replaced");
        return Result.REPLACED;
    }

    /** Links the existing Payroll Officer employee account, which must be a different sign-in from the Admin's. */
    public Result linkOfficer(String suppliedIssuer, String subject, Attestation attestation) {
        return guarded(() -> tx.execute(s -> doLinkOfficer(suppliedIssuer, subject, attestation)));
    }

    /**
     * A concurrent run can lose a unique-index race (one Admin, one link per subject). The loser's transaction has rolled back; it is
     * evaluated once more against the winner's committed state, which makes it a no-op or a clean refusal.
     */
    private Result guarded(java.util.function.Supplier<Result> run) {
        try {
            return run.get();
        } catch (DataIntegrityViolationException first) {
            try {
                return run.get();
            } catch (DataIntegrityViolationException second) {
                throw new ProvisioningRefused(Reason.SUBJECT_IN_USE);
            }
        }
    }

    private Result doProvisionAdmin(String suppliedIssuer, String subject, String adminEmail, String displayName, Attestation attestation) {
        attestation.requireComplete(evidenceCodes);
        requireIssuer(suppliedIssuer);
        String email = adminEmail == null ? "" : adminEmail.trim().toLowerCase(Locale.ROOT);
        if (!SubjectFingerprint.validSubject(subject) || !EMAIL.matcher(email).matches()
                || displayName == null || displayName.isBlank() || displayName.length() > 120) {
            throw new ProvisioningRefused(Reason.INVALID_INPUT);
        }
        requireNoEvidenceOfLocalUse();

        Optional<UUID> existing = activeAccount("ADMIN");
        if (existing.isPresent()) return existingAdminOutcome(existing.get(), subject, email);
        if (links.findActive(issuer, subject).isPresent()) {
            // Either another account holds this subject, or a concurrent run created THIS Admin (account and link commit together)
            // between the check above and this one: each statement sees the latest committed state, so look at the Admin again
            // before refusing. Without this a same-subject repeat could be refused instead of being the idempotent no-op.
            Optional<UUID> justCreated = activeAccount("ADMIN");
            if (justCreated.isPresent()) return existingAdminOutcome(justCreated.get(), subject, email);
            throw new ProvisioningRefused(Reason.SUBJECT_IN_USE);
        }

        UUID account = UUID.randomUUID();
        jdbc.update("INSERT INTO user_identity (id, email, password_hash, role, employee_id, display_name, active, created_at) "
                + "VALUES (?, ?, NULL, 'ADMIN', NULL, ?, true, ?)", account, email, displayName.trim(), now());
        links.create(account, issuer, subject, null);
        Map<String, Object> summary = attestationSummary(attestation);
        summary.put("subjectFingerprint", SubjectFingerprint.of(issuer, subject));
        audit.record(OPERATOR, "HOSTED_ADMIN_PROVISIONED", "USER_IDENTITY", account, summary);
        log.info("hosted provisioning: admin provisioned");
        return Result.CREATED;
    }

    /** An Admin already exists: the same subject is the idempotent no-op; anything else waits for the owner's recovery decision. */
    private Result existingAdminOutcome(UUID admin, String subject, String email) {
        // A repeat is a no-op only if it describes the SAME Admin: same subject AND same login email. A different email would mean the provider user and
        // this application disagree about who the Administrator is (the first email change would then compare against a stale address), so it is refused.
        String stored = jdbc.queryForObject("SELECT email FROM user_identity WHERE id = ?", String.class, admin);
        if (activeLinkSubject(admin).filter(subject::equals).isPresent()) {
            if (!stored.equalsIgnoreCase(email)) throw new ProvisioningRefused(Reason.ADMIN_EMAIL_MISMATCH);
            return Result.NO_CHANGE;
        }
        throw new ProvisioningRefused(Reason.ADMIN_EXISTS);           // replacing a lost Admin sign-in awaits the owner's decision (OQ-H-9)
    }

    private Result doLinkOfficer(String suppliedIssuer, String subject, Attestation attestation) {
        attestation.requireComplete(evidenceCodes);
        requireIssuer(suppliedIssuer);
        if (!SubjectFingerprint.validSubject(subject)) throw new ProvisioningRefused(Reason.INVALID_INPUT);
        requireNoEvidenceOfLocalUse();

        UUID admin = activeAccount("ADMIN").orElseThrow(() -> new ProvisioningRefused(Reason.ADMIN_NOT_PROVISIONED));
        String adminSubject = activeLinkSubject(admin).orElseThrow(() -> new ProvisioningRefused(Reason.ADMIN_NOT_PROVISIONED));
        if (adminSubject.equalsIgnoreCase(subject)) throw new ProvisioningRefused(Reason.SAME_SUBJECT);

        // An existing, active employee account (an Officer has an employee record by construction; the Admin has none).
        UUID officer = jdbc.query("SELECT id FROM user_identity WHERE role = 'PAYROLL_OFFICER' AND active AND employee_id IS NOT NULL",
                (rs, n) -> rs.getObject("id", UUID.class)).stream().findFirst().orElseThrow(() -> new ProvisioningRefused(Reason.OFFICER_ACCOUNT_MISSING));
        Optional<String> current = activeLinkSubject(officer);
        if (current.isPresent()) {
            if (current.get().equals(subject)) return Result.NO_CHANGE;
            throw new ProvisioningRefused(Reason.OFFICER_EXISTS);     // replacing the Officer's link awaits the owner's decision
        }
        if (links.findActive(issuer, subject).isPresent()) throw new ProvisioningRefused(Reason.SUBJECT_IN_USE);

        links.create(officer, issuer, subject, null);
        Map<String, Object> summary = attestationSummary(attestation);
        summary.put("subjectFingerprint", SubjectFingerprint.of(issuer, subject));
        summary.put("adminSubjectFingerprint", SubjectFingerprint.of(issuer, adminSubject));
        audit.record(OPERATOR, "HOSTED_OFFICER_LINKED", "USER_IDENTITY", officer, summary);
        log.info("hosted provisioning: officer linked");
        return Result.CREATED;
    }

    private void requireIssuer(String suppliedIssuer) {
        if (!issuer.equals(suppliedIssuer)) throw new ProvisioningRefused(Reason.ISSUER_MISMATCH);
    }

    /** H-8 (see {@link LocalUseEvidence}): a database that has ever run local mode is never used for hosted. */
    private void requireNoEvidenceOfLocalUse() {
        if (LocalUseEvidence.present(jdbc)) throw new ProvisioningRefused(Reason.LOCAL_DATABASE);
    }

    private Optional<UUID> activeAccount(String role) {
        return jdbc.query("SELECT id FROM user_identity WHERE role = ? AND active", (rs, n) -> rs.getObject("id", UUID.class), role).stream().findFirst();
    }

    private Optional<String> activeLinkSubject(UUID account) {
        return jdbc.query("SELECT subject FROM identity_link WHERE user_identity_id = ? AND issuer = ? AND status = 'ACTIVE'",
                (rs, n) -> rs.getString("subject"), account, issuer).stream().findFirst();
    }

    private Map<String, Object> attestationSummary(Attestation a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("operator", a.operatorLabel());
        m.put("evidenceCode", a.evidenceCode());
        m.put("attestationReference", a.reference());
        m.put("confirmed", true);
        return m;
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.clock().instant(), ZoneOffset.UTC);
    }
}
