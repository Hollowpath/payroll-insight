package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider.Failure;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider.ProviderFailure;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The Admin's sign-in access for an Employee record in hosted mode: send, resend or cancel an invitation, see whether access is pending,
 * active or revoked, and revoke it. Everything is keyed by the EMPLOYEE record the Admin is looking at; the account behind it must have
 * the EMPLOYEE role (the Admin and Payroll Officer links stay operator-only, {@link HostedProvisioning}).
 *
 * <p><b>Binding.</b> The identity link is created only from the subject the provider itself returns for the invitation, bound to the
 * configured issuer, inside the Admin's request. Nothing is ever matched by e-mail address at sign-in: the callback still resolves
 * (issuer, subject) through {@link IdentityLinkStore#findActive}. The provider's subject is the stable identity: the first send creates
 * the provider account from the address; every resend and cleanup then addresses it by that subject, so an edited address can neither
 * reach nor create another account. A provider answer with a different subject for an already-bound person, or with a subject already
 * linked to someone else, is refused and recorded, never linked.
 *
 * <p><b>The address.</b> The invitation row keeps a SHA-256 of the address each attempt was prepared for. A resend is refused, with no
 * provider call, once the record's address differs; a send still in flight when the address is edited does not bind the person it
 * reached (the unbound provider account is removed, best effort). The Admin's way out is {@link #cancel}: it ends a PENDING invitation
 * so a new one can be sent to the corrected address.
 *
 * <p><b>Retries and interruptions.</b> One row per account and a row lock make every step safe to repeat. The provider is called outside
 * any database transaction, so a short {@code SENDING} lease stops a double click from sending twice; a lease older than
 * {@link #SEND_LEASE} may be taken over. Every success and failure write is guarded by the attempt number and by {@code SENDING}, so a
 * request that outlived its lease can neither bind a link nor overwrite the newer attempt's outcome. A first send that may have created
 * the provider account but never bound it (crash, timeout) is ambiguous: the next first send finds an account at the address and
 * <b>fails closed</b> ({@link Failure#EXISTING_ACCOUNT}). An address match plus a waiting-for-first-sign-in status does not prove the account
 * is ours, so it is never linked, re-sent to, read or deleted; the Admin sees a reconciliation state ({@code needsReconciliation}) and the owner
 * resolves the account at the provider.
 *
 * <p><b>Revocation is final.</b> Revoking ends the link, and with it every live session on its very next request, and no new link can
 * follow it ({@link IdentityLinkStore#hasFinalRevocation}, and a database trigger for every route). Cancelling a pending invitation is
 * the one recorded exception, for a person who never signed in. Neither touches the employment record, pay, the last working day or any
 * payroll data, and the last working day never revokes access. Audit summaries carry attempt numbers, ids, fixed failure codes and a
 * subject fingerprint only: no address, subject or provider text. A plain class (not a bean); see {@link IdentityLinkStore}.
 */
public class EmployeeAccessService {
    /** A SENDING row younger than this means another request is still talking to the provider. */
    public static final Duration SEND_LEASE = Duration.ofMinutes(2);
    private static final String TARGET = "EMPLOYEE";
    private static final String DEFAULT_CANCEL_REASON = "Invitation cancelled";

    public enum Refusal { NOT_ADMIN, TARGET_NOT_EMPLOYEE }
    public enum Status { NOT_APPLICABLE, NOT_INVITED, PENDING, ACTIVE, REVOKED }

    /** Thrown after the refusal has been audited (in its own committed transaction); the endpoint maps it to 403. */
    public static class Refused extends RuntimeException {
        private final Refusal refusal;
        Refused(Refusal refusal) {
            super("Employee access action refused.");
            this.refusal = refusal;
        }
        public Refusal refusal() { return refusal; }
    }

    /** The provider step failed (and was recorded); nothing was linked by this attempt. The endpoint maps it to 502. */
    public static class SendFailed extends RuntimeException {
        private final Failure failure;
        SendFailed(Failure failure) {
            super(failure.name());
            this.failure = failure;
        }
        public Failure failure() { return failure; }
    }

    /** What the Admin sees. No address, subject or provider text. */
    public record AccessView(Status status, boolean invitationsEnabled, boolean canInvite, boolean canRevoke, boolean canCancel, boolean invitationExpired,
                             boolean sending, boolean interrupted, boolean recipientChanged, boolean needsReconciliation, boolean lastSendFailed, String failureMessage,
                             Instant sentAt, Instant expiresAt, Instant acceptedAt, int attempts) {}

    private record Account(UUID id, UUID employeeId, Role role, boolean active, String email, String name) {}
    private record Link(UUID id, String subject, String status) {}
    private record Invitation(String state, int attempts, OffsetDateTime startedAt, String failureCode, OffsetDateTime sentAt,
                              OffsetDateTime expiresAt, OffsetDateTime acceptedAt, String recipientHash) {}
    /** What one send attempt must do: a first send or a resend to a known subject. */
    private record Prepared(int attempt, String email, String name, String recipientHash, String resendSubject) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final IdentityLinkStore links;
    private final OperationalClock clock;
    private final String issuer;
    private final InvitationSettings settings;
    private final EmployeeInvitationProvider provider;   // null unless invitations are enabled

    public EmployeeAccessService(JdbcTemplate jdbc, TransactionTemplate tx, AuditService audit, IdentityLinkStore links, OperationalClock clock,
                                 String issuer, InvitationSettings settings, EmployeeInvitationProvider provider) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.links = links;
        this.clock = clock;
        this.issuer = issuer;
        this.settings = settings;
        this.provider = settings.enabled() ? provider : null;
    }

    // ---- reading ------------------------------------------------------------------------------------------------------

    public AccessView view(AppPrincipal caller, UUID employeeId) {
        Account account = requireAdminAndEmployeeTarget(caller, employeeId, "VIEW", false);
        return viewOf(account);
    }

    private AccessView viewOf(Account account) {
        if (account.role() != Role.EMPLOYEE) {
            return new AccessView(Status.NOT_APPLICABLE, provider != null, false, false, false, false, false, false, false, false, false, null, null, null, null, 0);
        }
        Link link = effectiveLink(account.id());
        Invitation inv = invitation(account.id());
        Instant now = clock.clock().instant();
        Status status = statusOf(link, inv);
        boolean leaseLive = inv != null && "SENDING".equals(inv.state()) && inv.startedAt().toInstant().isAfter(now.minus(SEND_LEASE));
        boolean interrupted = inv != null && "SENDING".equals(inv.state()) && !leaseLive;
        boolean expired = status == Status.PENDING && inv != null && inv.expiresAt() != null && !inv.expiresAt().toInstant().isAfter(now);
        boolean changed = status == Status.PENDING && inv != null && !recipientHash(account.email()).equals(inv.recipientHash());
        boolean failed = inv != null && "FAILED".equals(inv.state()) && status != Status.ACTIVE;
        boolean canInvite = provider != null && account.active() && !leaseLive && !changed && (status == Status.NOT_INVITED || status == Status.PENDING);
        boolean showInvitation = status != Status.NOT_INVITED && status != Status.NOT_APPLICABLE;
        return new AccessView(status, provider != null, canInvite, status == Status.PENDING || status == Status.ACTIVE, status == Status.PENDING,
                expired, leaseLive, interrupted, changed, failed && Failure.EXISTING_ACCOUNT.name().equals(inv.failureCode()), failed, failed ? messageOf(inv.failureCode()) : null,
                showInvitation && inv.sentAt() != null ? inv.sentAt().toInstant() : null, showInvitation && inv.expiresAt() != null ? inv.expiresAt().toInstant() : null,
                showInvitation && inv.acceptedAt() != null ? inv.acceptedAt().toInstant() : null, inv == null ? 0 : inv.attempts());
    }

    private static Status statusOf(Link link, Invitation inv) {
        if (link == null) return Status.NOT_INVITED;
        if ("ACTIVE".equals(link.status())) return inv == null || inv.acceptedAt() != null ? Status.ACTIVE : Status.PENDING;
        return Status.REVOKED;
    }

    private static String messageOf(String code) {
        try {
            return Failure.valueOf(code).message();
        } catch (RuntimeException e) {
            return "The last invitation could not be sent.";
        }
    }

    /** Only a hash of the address is ever kept, to notice that the record's address was edited after an attempt was prepared. */
    static String recipientHash(String email) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(email.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- inviting -----------------------------------------------------------------------------------------------------

    /**
     * Sends the invitation, or re-sends it (also after it expired or a send failed). Safe to repeat. Throws {@link SendFailed} after
     * recording a provider failure; throws Conflict if access was revoked or is already active, the address was edited since the
     * invitation was sent, another send is in progress, or this request was superseded by a newer attempt or a cancellation.
     */
    public AccessView invite(AppPrincipal caller, UUID employeeId) {
        Account account = requireAdminAndEmployeeTarget(caller, employeeId, "INVITE", true);
        if (provider == null) throw new ConflictException("Invitations are not enabled in this environment.");

        Prepared prepared = tx.execute(s -> prepare(caller, account.id()));
        EmployeeInvitationProvider.Invited invited;
        try {
            invited = prepared.resendSubject() != null ? provider.resend(prepared.resendSubject())
                    : provider.invite(prepared.email(), prepared.name());
        } catch (ProviderFailure f) {
            throw failed(caller, account, employeeId, prepared.attempt(), f.failure());
        } catch (RuntimeException e) {
            throw failed(caller, account, employeeId, prepared.attempt(), Failure.UNAVAILABLE);
        }
        try {
            return tx.execute(s -> complete(caller, account, employeeId, prepared, invited.subject()));
        } catch (FailedInTransaction f) {
            if (f.failure == Failure.RECIPIENT_CHANGED && prepared.resendSubject() == null) discardQuietly(invited.subject());   // reached someone we will not link
            throw failed(caller, account, employeeId, prepared.attempt(), f.failure);
        } catch (DataIntegrityViolationException e) {
            throw failed(caller, account, employeeId, prepared.attempt(), Failure.SUBJECT_IN_USE);    // a unique index decided a race
        }
    }

    private Prepared prepare(AppPrincipal caller, UUID account) {
        Account a = lockAccount(account);
        if (!a.active()) throw new ConflictException("That account is not active.");
        Link link = effectiveLink(account);
        Invitation inv = invitation(account);
        if (link != null && !"ACTIVE".equals(link.status())) {
            throw new ConflictException("Access for this employee was revoked. Revocation is final; a new invitation cannot be sent.");
        }
        if (statusOf(link, inv) == Status.ACTIVE) throw new ConflictException("This employee already has active access.");
        OffsetDateTime now = now();
        if (inv != null && "SENDING".equals(inv.state()) && inv.startedAt().toInstant().isAfter(now.toInstant().minus(SEND_LEASE))) {
            throw new ConflictException("An invitation is already being sent. Wait a moment and check the status.");
        }
        String hash = recipientHash(a.email());
        int attempt = inv == null ? 1 : inv.attempts() + 1;
        String resendSubject = null;
        if (link != null) {                                   // PENDING: the provider account is addressed by its subject, never the address
            if (!hash.equals(inv.recipientHash())) {
                throw new ConflictException("The login email was changed after this invitation was sent. Cancel the pending invitation, then send a new one to the corrected address.");
            }
            resendSubject = link.subject();
        }
        if (inv == null) {
            jdbc.update("INSERT INTO employee_access_invitation (user_identity_id, state, attempts, attempt_started_at, attempted_by, recipient_hash, updated_at) "
                    + "VALUES (?, 'SENDING', ?, ?, ?, ?, ?)", account, attempt, now, caller.userId(), hash, now);
        } else if (link != null) {
            jdbc.update("UPDATE employee_access_invitation SET state = 'SENDING', attempts = ?, attempt_started_at = ?, attempted_by = ?, failure_code = NULL, "
                    + "updated_at = ? WHERE user_identity_id = ?", attempt, now, caller.userId(), now, account);
        } else {                                              // a fresh first send: nothing from an earlier, unbound or cancelled attempt carries over
            jdbc.update("UPDATE employee_access_invitation SET state = 'SENDING', attempts = ?, attempt_started_at = ?, attempted_by = ?, recipient_hash = ?, "
                    + "failure_code = NULL, sent_at = NULL, expires_at = NULL, identity_link_id = NULL, accepted_at = NULL, updated_at = ? WHERE user_identity_id = ?",
                    attempt, now, caller.userId(), hash, now, account);
        }
        return new Prepared(attempt, a.email(), a.name(), hash, resendSubject);
    }

    private AccessView complete(AppPrincipal caller, Account account, UUID employeeId, Prepared prepared, String subject) {
        Account current = lockAccount(account.id());
        Invitation inv = invitation(account.id());
        // A newer attempt, or a cancellation, owns the row now: this request wrote nothing and binds nothing.
        if (inv == null || inv.attempts() != prepared.attempt() || !"SENDING".equals(inv.state())) {
            throw new ConflictException("A newer invitation attempt or a cancellation replaced this request. Check the status.");
        }
        if (!recipientHash(current.email()).equals(prepared.recipientHash())) throw new FailedInTransaction(Failure.RECIPIENT_CHANGED);
        Link link = effectiveLink(account.id());
        if (link != null && !"ACTIVE".equals(link.status())) throw new FailedInTransaction(Failure.ACCESS_REVOKED);
        UUID linkId;
        boolean created = false;
        if (link != null) {
            if (!link.subject().equals(subject)) throw new FailedInTransaction(Failure.IDENTITY_MISMATCH);
            linkId = link.id();
        } else {
            Long taken = jdbc.queryForObject("SELECT count(*) FROM identity_link WHERE issuer = ? AND subject = ? AND status = 'ACTIVE'", Long.class, issuer, subject);
            if (taken != null && taken > 0) throw new FailedInTransaction(Failure.SUBJECT_IN_USE);
            linkId = links.create(account.id(), issuer, subject, caller.userId());     // the unique indexes decide a race
            created = true;
        }
        OffsetDateTime now = now();
        OffsetDateTime expires = now.plus(settings.validity());
        int rows = jdbc.update("UPDATE employee_access_invitation SET state = 'SENT', failure_code = NULL, sent_at = ?, expires_at = ?, identity_link_id = ?, updated_at = ? "
                + "WHERE user_identity_id = ? AND attempts = ? AND state = 'SENDING'", now, expires, linkId, now, account.id(), prepared.attempt());
        if (rows != 1) throw new ConflictException("A newer invitation attempt or a cancellation replaced this request. Check the status.");
        Actor actor = caller.asActor();
        String fingerprint = SubjectFingerprint.of(issuer, subject);
        if (created) {
            Map<String, Object> linked = new LinkedHashMap<>();
            linked.put("linkId", linkId.toString());
            linked.put("subjectFingerprint", fingerprint);
            audit.record(actor, "IDENTITY_LINK_CREATED", "USER_IDENTITY", account.id(), linked);
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("attempt", prepared.attempt());
        summary.put("linkId", linkId.toString());
        summary.put("subjectFingerprint", fingerprint);
        summary.put("expiresAt", expires.toInstant().toString());
        audit.record(actor, "EMPLOYEE_ACCESS_INVITE_SENT", TARGET, employeeId, summary);
        return viewOf(account);
    }

    /** Raised inside the completion transaction to roll it back; {@link #invite} turns it into a recorded failure. */
    private static final class FailedInTransaction extends RuntimeException {
        final Failure failure;
        FailedInTransaction(Failure failure) {
            super(failure.name(), null, false, false);
            this.failure = failure;
        }
    }

    /** Records the failure for THIS attempt only: if a newer attempt or a cancellation owns the row, nothing is written. */
    private RuntimeException failed(AppPrincipal caller, Account account, UUID employeeId, int attempt, Failure failure) {
        boolean[] wrote = new boolean[1];
        tx.executeWithoutResult(s -> {
            int rows = jdbc.update("UPDATE employee_access_invitation SET state = 'FAILED', failure_code = ?, updated_at = ? "
                    + "WHERE user_identity_id = ? AND attempts = ? AND state = 'SENDING'", failure.name(), now(), account.id(), attempt);
            if (rows != 1) return;
            wrote[0] = true;
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("attempt", attempt);
            summary.put("failure", failure.name());
            audit.record(caller.asActor(), "EMPLOYEE_ACCESS_INVITE_FAILED", TARGET, employeeId, summary);
        });
        if (!wrote[0]) return new ConflictException("A newer invitation attempt or a cancellation replaced this request. Check the status.");
        return new SendFailed(failure);
    }

    private boolean discardQuietly(String subject) {
        try {
            return provider.discard(subject);
        } catch (ProviderFailure | RuntimeException e) {
            return false;
        }
    }

    // ---- cancelling and revoking --------------------------------------------------------------------------------------

    /**
     * Ends a PENDING invitation (the person has never signed in) so a new one can be sent, for example to a corrected address. The link
     * is revoked and recorded as a cancellation, so it does not count as a revocation of access; the unused provider account is then
     * removed, best effort, and the outcome audited. An active person is revoked, not cancelled.
     */
    public AccessView cancel(AppPrincipal caller, UUID employeeId, String reason) {
        Account account = requireAdminAndEmployeeTarget(caller, employeeId, "CANCEL", true);
        String trimmed = reason == null || reason.trim().isEmpty() ? DEFAULT_CANCEL_REASON : reason.trim();
        if (trimmed.length() > 200) throw new ValidationFailedException("reason", "Enter a reason of at most 200 characters.");
        String subject = tx.execute(s -> {
            lockAccount(account.id());
            jdbc.queryForList("SELECT 1 FROM employee_access_invitation WHERE user_identity_id = ? FOR UPDATE", account.id());   // serialises with a sign-in's acceptance
            Link link = effectiveLink(account.id());
            Invitation inv = invitation(account.id());
            if (statusOf(link, inv) != Status.PENDING) {
                throw new ConflictException(statusOf(link, inv) == Status.ACTIVE ? "This employee has signed in. Revoke access instead of cancelling."
                        : "There is no pending invitation to cancel.");
            }
            if (!links.revoke(link.id(), caller.userId(), trimmed)) throw new ConflictException("The invitation was already ended.");
            OffsetDateTime now = now();
            jdbc.update("INSERT INTO employee_invitation_cancellation (identity_link_id, user_identity_id, cancelled_at, cancelled_by) VALUES (?, ?, ?, ?)",
                    link.id(), account.id(), now, caller.userId());
            jdbc.update("UPDATE employee_access_invitation SET state = 'CANCELLED', updated_at = ? WHERE user_identity_id = ?", now, account.id());
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("linkId", link.id().toString());
            summary.put("subjectFingerprint", SubjectFingerprint.of(issuer, link.subject()));
            audit.record(caller.asActor(), "EMPLOYEE_ACCESS_INVITE_CANCELLED", TARGET, employeeId, summary);
            return link.subject();
        });
        String cleanup;
        if (provider == null) {
            cleanup = "NOT_CONFIGURED";
        } else {
            try {
                cleanup = provider.discard(subject) ? "DELETED" : "LEFT_IN_PLACE";
            } catch (ProviderFailure f) {
                cleanup = "FAILED_" + f.failure().name();
            } catch (RuntimeException e) {
                cleanup = "FAILED_" + Failure.UNAVAILABLE.name();
            }
        }
        String outcome = cleanup;
        tx.executeWithoutResult(s -> audit.record(caller.asActor(), "EMPLOYEE_ACCESS_INVITE_CLEANUP", TARGET, employeeId, Map.of("providerAccount", outcome)));
        return viewOf(account);
    }

    /** Revokes the link and ends its sessions. Final: no invitation or link can follow. Employment and payroll records are untouched. */
    public AccessView revoke(AppPrincipal caller, UUID employeeId, String reason) {
        Account account = requireAdminAndEmployeeTarget(caller, employeeId, "REVOKE", true);
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.isEmpty() || trimmed.length() > 200) {
            throw new ValidationFailedException("reason", "Enter a reason of at most 200 characters.");
        }
        return tx.execute(s -> {
            lockAccount(account.id());
            Map<String, Object> active = jdbc.queryForList("SELECT id, subject FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE' FOR UPDATE", account.id())
                    .stream().findFirst().orElse(null);
            if (active == null) {
                throw effectiveLink(account.id()) == null ? new NotFoundException("This employee has no access to revoke.")
                        : new ConflictException("Access was already revoked.");
            }
            UUID linkId = (UUID) active.get("id");
            if (!links.revoke(linkId, caller.userId(), trimmed)) throw new ConflictException("Access was already revoked.");
            Map<String, Object> summary = new LinkedHashMap<>();         // the reason lives on the link row, not in the audit summary
            summary.put("linkId", linkId.toString());
            summary.put("subjectFingerprint", SubjectFingerprint.of(issuer, (String) active.get("subject")));
            audit.record(caller.asActor(), "EMPLOYEE_ACCESS_REVOKED", TARGET, employeeId, summary);
            return viewOf(account);
        });
    }

    // ---- shared -------------------------------------------------------------------------------------------------------

    /** Refuses (after auditing the refusal) unless the caller is the Admin and the record's account has the EMPLOYEE role. */
    private Account requireAdminAndEmployeeTarget(AppPrincipal caller, UUID employeeId, String action, boolean mustBeEmployee) {
        if (caller.role() != Role.ADMIN) refuse(caller, employeeId, action, Refusal.NOT_ADMIN);    // before any lookup: nothing about the target leaks
        Account account = jdbc.query(ACCOUNT_SQL, (rs, n) -> account(rs), employeeId).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Employee not found."));
        if (account.role() != Role.EMPLOYEE && mustBeEmployee) refuse(caller, employeeId, action, Refusal.TARGET_NOT_EMPLOYEE);
        return account;
    }

    private void refuse(AppPrincipal caller, UUID employeeId, String action, Refusal why) {
        Actor actor = caller.asActor();
        tx.executeWithoutResult(s -> audit.record(actor, "EMPLOYEE_ACCESS_REFUSED", TARGET, employeeId, Map.of("action", action, "reason", why.name())));
        throw new Refused(why);
    }

    private static final String ACCOUNT_SQL = "SELECT u.id, u.employee_id, u.role, u.active, u.email, e.full_name FROM user_identity u "
            + "JOIN employee e ON e.id = u.employee_id WHERE u.employee_id = ?";

    private static Account account(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Account(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class), Role.valueOf(rs.getString("role")),
                rs.getBoolean("active"), rs.getString("email"), rs.getString("full_name"));
    }

    private Account lockAccount(UUID accountId) {
        return jdbc.query("SELECT u.id, u.employee_id, u.role, u.active, u.email, e.full_name FROM user_identity u JOIN employee e ON e.id = u.employee_id "
                        + "WHERE u.id = ? FOR UPDATE OF u", (rs, n) -> account(rs), accountId).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Employee not found."));
    }

    /** The link that decides the status: the ACTIVE one, else the latest REVOKED one that was not a cancelled invitation, else none. */
    private Link effectiveLink(UUID accountId) {
        List<Link> rows = jdbc.query("SELECT l.id, l.subject, l.status FROM identity_link l WHERE l.user_identity_id = ? AND (l.status = 'ACTIVE' "
                        + "OR NOT EXISTS (SELECT 1 FROM employee_invitation_cancellation c WHERE c.identity_link_id = l.id)) "
                        + "ORDER BY (l.status = 'ACTIVE') DESC, l.created_at DESC LIMIT 1",
                (rs, n) -> new Link(rs.getObject("id", UUID.class), rs.getString("subject"), rs.getString("status")), accountId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Invitation invitation(UUID accountId) {
        List<Invitation> rows = jdbc.query("SELECT state, attempts, attempt_started_at, failure_code, sent_at, expires_at, accepted_at, recipient_hash "
                        + "FROM employee_access_invitation WHERE user_identity_id = ?",
                (rs, n) -> new Invitation(rs.getString("state"), rs.getInt("attempts"), rs.getObject("attempt_started_at", OffsetDateTime.class), rs.getString("failure_code"),
                        rs.getObject("sent_at", OffsetDateTime.class), rs.getObject("expires_at", OffsetDateTime.class), rs.getObject("accepted_at", OffsetDateTime.class),
                        rs.getString("recipient_hash")),
                accountId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.clock().instant(), ZoneOffset.UTC);
    }
}
