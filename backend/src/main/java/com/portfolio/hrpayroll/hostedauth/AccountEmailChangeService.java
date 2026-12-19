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
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Changing a person's login email with the identity provider's OWN verification of the new address.
 *
 * <p><b>Who decides.</b> The provider sends a code to the NEW address and keeps the old address in force until the account holder, signed
 * in, confirms that code with their own access token ({@link AccountProvider#confirmEmail}). An Admin can start a change for an Employee or
 * the Payroll Officer, and a signed-in person (including the sole Administrator) can start their own, but nobody can complete one for
 * someone else: the code goes to the new mailbox and only the holder's own token accepts it. The application never marks an address
 * verified itself. The link is (issuer, subject) and is never touched: the email is only the application's own record and the address
 * the provider signs in with.
 *
 * <p><b>Two systems, no shared transaction.</b> The change is recorded first (one open change per account and one open claim per address,
 * enforced by unique indexes), then the provider is asked, then the provider is asked again to confirm, and only then does the database
 * take the new address. Every step is retried or reconciled from the provider's own account state ({@link #reconcile}): a timeout after
 * the provider already changed is healed by reading it, never guessed. A provider that has a different address than the database and no
 * open change is reported as DIVERGED and never auto-adopted (that would let a stray provider change rewrite the application's record).
 *
 * <p><b>Takeover and enumeration.</b> The old address keeps working until the new one is verified; a duplicate or already-claimed address
 * is refused with one generic message; the address is never put in the audit log (only ids and a short hash fingerprint). A plain class.
 */
public class AccountEmailChangeService {
    public static final Duration VALIDITY = Duration.ofHours(24);
    private static final Pattern EMAIL = Pattern.compile("[a-z0-9._%+-]{1,64}@[a-z0-9.-]{1,185}");
    private static final String GENERIC_REFUSAL = "That address cannot be used for this account.";

    public enum State { NONE, REQUESTING, AWAITING_CODE, CONFIRMING, COMMITTED, CANCELLED, EXPIRED, FAILED }

    /** How long a confirmation in flight keeps others out; after it a retry or reconcile may take over. */
    public static final Duration CONFIRM_LEASE = Duration.ofSeconds(60);

    public record View(State state, Instant expiresAt, String maskedNewEmail, boolean startedByAdmin, boolean diverged, String failureMessage,
                       boolean canStart, boolean canConfirm, boolean canCancel) {}

    private record Change(UUID id, UUID accountId, String newEmail, UUID initiatedBy, State state, String failureCode, Instant expiresAt, Instant confirmStartedAt, UUID attempt) {}
    private record Target(UUID accountId, Role role, boolean active, String email, String subject, boolean suspended) {}

    /** The provider step failed (and was recorded). The endpoint maps it to 502 (or 400 for a wrong code). */
    public static class StepFailed extends RuntimeException {
        private final Failure failure;
        StepFailed(Failure failure) {
            super(failure.name());
            this.failure = failure;
        }
        public Failure failure() { return failure; }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final OperationalClock clock;
    private final String issuer;
    private final AccountProvider accounts;
    private final StepUpTokens stepUp;
    private volatile Runnable staleWindow = () -> {};

    public AccountEmailChangeService(JdbcTemplate jdbc, TransactionTemplate tx, AuditService audit, OperationalClock clock, String issuer,
                                     AccountProvider accounts, StepUpTokens stepUp) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
        this.issuer = issuer;
        this.accounts = accounts;
        this.stepUp = stepUp;
    }

    /**
     * TEST SEAM. Runs between an expiry or lease-lapse check's read and its fenced write, the window in which another request can change the row.
     * Production code never sets it.
     */
    public void betweenReadAndWriteForTest(Runnable hook) {
        this.staleWindow = hook;
    }

    // ---- reading ------------------------------------------------------------------------------------------------------

    /** The caller's own change. {@code sessionId} says whether a fresh sign-in has produced the token needed to confirm. */
    public View viewOwn(AppPrincipal caller, UUID sessionId) {
        return view(target(caller.userId()), sessionId, false);
    }

    /** An Admin's view of an Employee's or the Officer's change (never the Administrator's own). */
    public View viewFor(AppPrincipal admin, UUID employeeId) {
        return view(adminTarget(admin, employeeId), null, true);
    }

    private View view(Target t, UUID sessionId, boolean asAdmin) {
        expireIfDue(t.accountId());
        Change open = open(t.accountId());
        Change last = open != null ? open : latest(t.accountId());
        boolean enabled = accounts != null && t.subject() != null && !t.suspended() && t.active();
        boolean diverged = false;
        if (open == null && accounts != null && t.subject() != null) {
            try {
                AccountProvider.Account seen = accounts.describe(t.subject());
                diverged = seen.exists() && seen.email() != null && !seen.email().equalsIgnoreCase(t.email());
            } catch (ProviderFailure | RuntimeException ignored) {
                // unknown: not reported as diverged
            }
        }
        String failure = last != null && last.state() == State.FAILED ? messageOf(last.failureCode()) : null;
        boolean inFlight = open != null && open.state() == State.CONFIRMING;
        boolean canConfirm = !asAdmin && open != null && (open.state() == State.AWAITING_CODE || (inFlight && leaseLapsed(open))) && sessionId != null && stepUp != null && stepUp.ready(sessionId);
        return new View(last == null ? State.NONE : last.state(), last == null ? null : last.expiresAt(),
                open == null ? null : mask(open.newEmail()), open != null && !open.initiatedBy().equals(t.accountId()), diverged, failure,
                enabled && open == null, canConfirm, open != null && !inFlight);
    }

    // ---- starting -----------------------------------------------------------------------------------------------------

    /** The holder starts their own change (any role, including the sole Administrator). */
    public View startOwn(AppPrincipal caller, String newEmail) {
        return start(target(caller.userId()), caller, newEmail, null);
    }

    /** An Admin starts a change for an Employee or the Payroll Officer. */
    public View startFor(AppPrincipal admin, UUID employeeId, String newEmail) {
        return start(adminTarget(admin, employeeId), admin, newEmail, null);
    }

    private View start(Target t, AppPrincipal caller, String raw, UUID sessionId) {
        if (accounts == null) throw new ConflictException("Login email changes are not available in this environment.");
        String email = normalise(raw);
        if (!t.active() || t.suspended() || t.subject() == null) {
            throw new ConflictException("A login email can be changed only for a person with active sign-in access.");
        }
        if (email.equalsIgnoreCase(t.email())) throw new ValidationFailedException("newEmail", "Enter a different email address.");
        OffsetDateTime now = now();
        Change change;
        try {
            change = tx.execute(s -> {
                lockAccount(t.accountId());
                Change existing = open(t.accountId());
                if (existing != null) {
                    // The same address again is a retry of the same request (idempotent); anything else waits for it to finish or be cancelled.
                    if (existing.newEmail().equals(email) && existing.state() == State.REQUESTING) return existing;
                    throw new ConflictException("A login email change is already in progress. Complete or cancel it first.");
                }
                Long taken = jdbc.queryForObject("SELECT count(*) FROM user_identity WHERE lower(email) = ?", Long.class, email);
                if (taken != null && taken > 0) throw new ConflictException(GENERIC_REFUSAL);
                UUID id = UUID.randomUUID();
                jdbc.update("INSERT INTO account_email_change (id, user_identity_id, new_email, initiated_by, state, created_at, expires_at) VALUES (?, ?, ?, ?, 'REQUESTING', ?, ?)",
                        id, t.accountId(), email, caller.userId(), now, now.plus(VALIDITY));
                audit.record(caller.asActor(), "ACCOUNT_EMAIL_CHANGE_REQUESTED", "USER_IDENTITY", t.accountId(),
                        Map.of("changeId", id.toString(), "newAddress", fingerprint(email), "byAdmin", !caller.userId().equals(t.accountId())));
                return new Change(id, t.accountId(), email, caller.userId(), State.REQUESTING, null, now.plus(VALIDITY).toInstant(), null, null);
            });
        } catch (DataIntegrityViolationException claimed) {
            throw new ConflictException(GENERIC_REFUSAL);                     // a unique index: another open change already claims this address
        }
        try {
            accounts.requestEmailChange(t.subject(), email);
        } catch (ProviderFailure f) {
            if (f.failure() == Failure.ADDRESS_IN_USE || f.failure() == Failure.REJECTED) {
                finish(change, State.FAILED, f.failure().name(), caller.asActor(), t.accountId(), "ACCOUNT_EMAIL_CHANGE_FAILED");
                throw new ConflictException(GENERIC_REFUSAL);
            }
            throw failedStep(caller, t.accountId(), "REQUEST", f.failure());    // unknown outcome: stays REQUESTING; a retry or reconcile settles it
        } catch (RuntimeException e) {
            throw failedStep(caller, t.accountId(), "REQUEST", Failure.UNAVAILABLE);
        }
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE account_email_change SET state = 'AWAITING_CODE' WHERE id = ? AND state = 'REQUESTING'", change.id());
            audit.record(caller.asActor(), "ACCOUNT_EMAIL_CHANGE_CODE_SENT", "USER_IDENTITY", t.accountId(), Map.of("changeId", change.id().toString()));
        });
        return view(target(t.accountId()), sessionId, !caller.userId().equals(t.accountId()));
    }

    // ---- confirming (the holder only) ---------------------------------------------------------------------------------

    /**
     * The signed-in holder enters the code from the new mailbox. Needs the holder's own step-up token (a fresh sign-in that asked for it).
     * On success the provider's account is read back, and only if it now signs in with the new address, verified, does the database commit.
     */
    public View confirm(AppPrincipal caller, UUID sessionId, String code) {
        if (accounts == null) throw new ConflictException("Login email changes are not available in this environment.");
        Target t = target(caller.userId());
        expireIfDue(t.accountId());
        String cleaned = code == null ? "" : code.trim();
        if (!cleaned.matches("[0-9]{4,10}")) throw new ValidationFailedException("code", "Enter the numeric code from the email.");
        if (stepUp == null || !stepUp.ready(sessionId)) throw new StepFailed(Failure.ACCESS_DENIED);      // a fresh step-up sign-in is needed first
        // Claim the change atomically: only one confirmation can be in flight, and while it is neither a cancellation nor an expiry can touch it.
        Change claimed = tx.execute(s -> {
            lockAccount(t.accountId());
            Change open = open(t.accountId());
            if (open == null) throw new ConflictException("There is no login email change to confirm.");
            if (open.state() == State.CONFIRMING && !leaseLapsed(open)) throw new ConflictException("A confirmation is already in progress. Re-check its status in a moment.");
            if (open.state() == State.REQUESTING) throw new ConflictException("The code has not been sent yet. Re-check the status first.");
            OffsetDateTime now = now();
            UUID attempt = UUID.randomUUID();
            // Fenced on the exact row version read under the lock: it is claimed (or taken over after a lapsed lease) by exactly one confirmation.
            if (fenced("state = 'CONFIRMING', confirm_started_at = ?, confirm_attempt = ?", open, now, attempt) != 1) throw new ConflictException("A confirmation is already in progress. Re-check its status in a moment.");
            return new Change(open.id(), open.accountId(), open.newEmail(), open.initiatedBy(), State.CONFIRMING, null, open.expiresAt(), now.toInstant(), attempt);
        });
        String token = stepUp.use(sessionId);
        if (token == null) {
            release(claimed, caller, t);                                          // the token ended meanwhile: nothing was sent, so back to waiting for the code
            throw new StepFailed(Failure.ACCESS_DENIED);
        }
        try {
            accounts.confirmEmail(token, cleaned);
        } catch (ProviderFailure f) {
            if (f.failure() == Failure.CODE_INVALID || f.failure() == Failure.ACCESS_DENIED) {
                release(claimed, caller, t);                                      // definitive refusal: nothing changed, the holder may try again
            }
            // Anything else is an UNKNOWN outcome (a timeout may have applied the change). The row stays CONFIRMING so reconcile decides from the provider.
            throw failedStep(caller, t.accountId(), "CONFIRM", f.failure());
        } catch (RuntimeException e) {
            throw failedStep(caller, t.accountId(), "CONFIRM", Failure.UNAVAILABLE);
        }
        stepUp.drop(sessionId);                                                   // the code was accepted: the holder's tokens have done their one job, end them now
        return commitIfProviderAgrees(caller, t, claimed, sessionId);
    }

    /** Back to waiting for the code, only if this very confirmation still owns the row. */
    private void release(Change claimed, AppPrincipal caller, Target t) {
        // Fenced on this very attempt: if a newer confirmation took over (or the change moved on) this stale release does nothing.
        tx.executeWithoutResult(s -> fenced("state = 'AWAITING_CODE', confirm_started_at = NULL, confirm_attempt = NULL", claimed));
    }

    /**
     * Updates the row only if it is still EXACTLY as it was read: same id, same state and same confirmation attempt. Every state change in this
     * class goes through here (or an equivalent explicit fence), so an operation working from a stale read can never overwrite a newer one.
     */
    private int fenced(String set, Change seen, Object... params) {
        Object[] args = java.util.Arrays.copyOf(params, params.length + 3);
        args[params.length] = seen.id();
        args[params.length + 1] = seen.state().name();
        args[params.length + 2] = seen.attempt();
        return jdbc.update("UPDATE account_email_change SET " + set + " WHERE id = ? AND state = ? AND confirm_attempt IS NOT DISTINCT FROM ?", args);
    }

    private boolean leaseLapsed(Change c) {
        return c.confirmStartedAt() == null || !c.confirmStartedAt().plus(CONFIRM_LEASE).isAfter(clock.clock().instant());
    }

    /** Re-reads the provider and finishes (or expires) the change from what the provider actually says. Safe to repeat. */
    public View reconcile(AppPrincipal caller, UUID sessionId, UUID employeeIdOrNull) {
        Target t = employeeIdOrNull == null ? target(caller.userId()) : adminTarget(caller, employeeIdOrNull);
        if (accounts == null) throw new ConflictException("Login email changes are not available in this environment.");
        expireIfDue(t.accountId());
        Change open = open(t.accountId());
        if (open == null) return view(t, sessionId, employeeIdOrNull != null);
        if (open.state() == State.REQUESTING) return view(t, sessionId, employeeIdOrNull != null);
        View result = commitIfProviderAgrees(caller, t, open, sessionId);
        // A confirmation whose lease lapsed and that the provider did NOT apply is over: the holder may enter the code again (or it expires normally).
        Change again = open(t.accountId());
        if (again != null && again.state() == State.CONFIRMING && leaseLapsed(again)) {
            staleWindow.run();
            tx.executeWithoutResult(s -> fenced("state = 'AWAITING_CODE', confirm_started_at = NULL, confirm_attempt = NULL", again));   // only if it is still that very lapsed attempt
            return view(t, sessionId, employeeIdOrNull != null);
        }
        return result;
    }

    private View commitIfProviderAgrees(AppPrincipal caller, Target t, Change open, UUID sessionId) {
        Actor actor = caller.asActor();
        AccountProvider.Account seen;
        try {
            seen = accounts.describe(t.subject());
        } catch (ProviderFailure f) {
            throw failedStep(caller, t.accountId(), "READ_BACK", f.failure());
        } catch (RuntimeException e) {
            throw failedStep(caller, t.accountId(), "READ_BACK", Failure.UNAVAILABLE);
        }
        boolean applied = seen.exists() && seen.emailVerified() && seen.email() != null && seen.email().equalsIgnoreCase(open.newEmail());
        if (!applied) return view(t, sessionId, false);                          // the provider has not applied it (yet): nothing changes here
        try {
            tx.executeWithoutResult(s -> {
                lockAccount(t.accountId());
                int moved = fenced("state = 'COMMITTED', completed_at = ?", open, now());
                if (moved != 1) return;      // cancelled or replaced in the meantime: the provider now differs from this record, which the view reports as diverged, never adopted
                jdbc.update("UPDATE user_identity SET email = ? WHERE id = ?", open.newEmail(), t.accountId());
                audit.record(actor, "ACCOUNT_EMAIL_CHANGE_COMMITTED", "USER_IDENTITY", t.accountId(),
                        Map.of("changeId", open.id().toString(), "newAddress", fingerprint(open.newEmail()), "oldAddress", fingerprint(t.email())));
            });
        } catch (DataIntegrityViolationException e) {
            // Another account took the address in the meantime. The provider already changed: record it loudly for the owner (DIVERGED), do not guess.
            finish(open, State.FAILED, Failure.ADDRESS_IN_USE.name(), actor, t.accountId(), "ACCOUNT_EMAIL_CHANGE_FAILED");
            throw new StepFailed(Failure.ADDRESS_IN_USE);
        }
        return view(target(t.accountId()), sessionId, false);
    }

    // ---- cancelling ---------------------------------------------------------------------------------------------------

    public View cancelOwn(AppPrincipal caller, UUID sessionId) {
        return cancel(target(caller.userId()), caller, sessionId, false);
    }

    public View cancelFor(AppPrincipal admin, UUID employeeId) {
        return cancel(adminTarget(admin, employeeId), admin, null, true);
    }

    private View cancel(Target t, AppPrincipal caller, UUID sessionId, boolean asAdmin) {
        tx.executeWithoutResult(s -> {
            lockAccount(t.accountId());
            Change open = open(t.accountId());
            if (open == null) throw new ConflictException("There is no login email change to cancel.");
            if (open.state() == State.CONFIRMING) throw new ConflictException("A confirmation is in progress, so the change cannot be cancelled. Re-check its status first.");
            int moved = fenced("state = 'CANCELLED', completed_at = ?", open, now());
            if (moved != 1) throw new ConflictException("The change just moved on. Re-check its status.");
            audit.record(caller.asActor(), "ACCOUNT_EMAIL_CHANGE_CANCELLED", "USER_IDENTITY", t.accountId(), Map.of("changeId", open.id().toString()));
        });
        if (stepUp != null) stepUp.dropForAccount(t.accountId());          // whoever cancelled, the holder's provider tokens end with the change
        return view(target(t.accountId()), sessionId, asAdmin);
    }

    // ---- shared -------------------------------------------------------------------------------------------------------

    private Target adminTarget(AppPrincipal admin, UUID employeeId) {
        if (admin.role() != Role.ADMIN) throw new ConflictException("Only the Administrator can change another person's login email.");
        List<UUID> ids = jdbc.queryForList("SELECT id FROM user_identity WHERE employee_id = ?", UUID.class, employeeId);
        if (ids.isEmpty()) throw new NotFoundException("Employee not found.");
        Target t = target(ids.get(0));
        if (t.role() == Role.ADMIN) throw new ConflictException("The Administrator changes their own login email.");
        return t;
    }

    private Target target(UUID accountId) {
        List<Target> rows = jdbc.query("""
                SELECT u.id, u.role, u.active, u.email,
                       (SELECT l.subject FROM identity_link l WHERE l.user_identity_id = u.id AND l.status = 'ACTIVE' AND l.issuer = ? LIMIT 1) AS subject,
                       EXISTS (SELECT 1 FROM account_suspension sp WHERE sp.user_identity_id = u.id AND sp.reinstated_at IS NULL) AS suspended
                FROM user_identity u WHERE u.id = ?""",
                (rs, n) -> new Target(rs.getObject("id", UUID.class), Role.valueOf(rs.getString("role")), rs.getBoolean("active"), rs.getString("email"),
                        rs.getString("subject"), rs.getBoolean("suspended")), issuer, accountId);
        if (rows.isEmpty()) throw new NotFoundException("Account not found.");
        return rows.get(0);
    }

    private void lockAccount(UUID accountId) {
        jdbc.queryForList("SELECT 1 FROM user_identity WHERE id = ? FOR UPDATE", accountId);
    }

    private Change open(UUID accountId) {
        return one("SELECT id, user_identity_id, new_email, initiated_by, state, failure_code, expires_at, confirm_started_at, confirm_attempt FROM account_email_change "
                + "WHERE user_identity_id = ? AND state IN ('REQUESTING', 'AWAITING_CODE', 'CONFIRMING')", accountId);
    }

    private Change latest(UUID accountId) {
        return one("SELECT id, user_identity_id, new_email, initiated_by, state, failure_code, expires_at, confirm_started_at, confirm_attempt FROM account_email_change "
                + "WHERE user_identity_id = ? ORDER BY created_at DESC LIMIT 1", accountId);
    }

    private Change one(String sql, UUID accountId) {
        List<Change> rows = jdbc.query(sql, (rs, n) -> new Change(rs.getObject("id", UUID.class), rs.getObject("user_identity_id", UUID.class), rs.getString("new_email"),
                rs.getObject("initiated_by", UUID.class), State.valueOf(rs.getString("state")), rs.getString("failure_code"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getObject("confirm_started_at", OffsetDateTime.class) == null ? null : rs.getObject("confirm_started_at", OffsetDateTime.class).toInstant(),
                rs.getObject("confirm_attempt", UUID.class)), accountId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void expireIfDue(UUID accountId) {
        Change open = open(accountId);
        if (open != null && open.state() != State.CONFIRMING && !open.expiresAt().isAfter(clock.clock().instant())) {      // a confirmation in flight is never expired under the holder
            staleWindow.run();
            // Fenced on the state and attempt it READ and on the expiry itself: if a confirmation claimed the row since, this expires nothing.
            boolean expired = Boolean.TRUE.equals(tx.execute(s -> {
                int rows = jdbc.update("UPDATE account_email_change SET state = 'EXPIRED', completed_at = ? WHERE id = ? AND state = ? AND confirm_attempt IS NOT DISTINCT FROM ? AND expires_at <= ?",
                        now(), open.id(), open.state().name(), open.attempt(), now());
                if (rows == 1) audit.record(Actor.system("EMAIL_CHANGE"), "ACCOUNT_EMAIL_CHANGE_EXPIRED", "USER_IDENTITY", accountId, Map.of("changeId", open.id().toString(), "outcome", State.EXPIRED.name()));
                return rows == 1;
            }));
            if (expired && stepUp != null) stepUp.dropForAccount(accountId);
        }
    }

    /** Ends the change as FAILED, fenced on the exact row version the caller saw. */
    private void finish(Change seen, State state, String failureCode, Actor actor, UUID accountId, String auditType) {
        tx.executeWithoutResult(s -> {
            int rows = fenced("state = ?, failure_code = ?, completed_at = ?", seen, state.name(), failureCode, now());
            if (rows == 1) audit.record(actor, auditType, "USER_IDENTITY", accountId, Map.of("changeId", seen.id().toString(), "outcome", failureCode == null ? state.name() : failureCode));
        });
    }

    private RuntimeException failedStep(AppPrincipal caller, UUID accountId, String step, Failure failure) {
        tx.executeWithoutResult(s -> audit.record(caller.asActor(), "ACCOUNT_EMAIL_CHANGE_STEP_FAILED", "USER_IDENTITY", accountId,
                Map.of("step", step, "failure", failure.name())));
        return new StepFailed(failure);
    }

    private static String messageOf(String code) {
        try {
            return Failure.valueOf(code).message();
        } catch (RuntimeException e) {
            return "The login email change did not complete.";
        }
    }

    static String normalise(String raw) {
        String email = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (email.length() > 254 || !EMAIL.matcher(email).matches()) throw new ValidationFailedException("newEmail", "Enter a valid email address.");
        return email;
    }

    /** A short non-reversible tag so audit rows can be matched to an address without containing it. */
    static String fingerprint(String email) {
        return EmployeeAccessService.recipientHash(email).substring(0, 12);
    }

    static String mask(String email) {
        int at = email.indexOf('@');
        if (at < 1) return "***";
        String domain = email.substring(at + 1);
        return email.charAt(0) + "***@" + domain.charAt(0) + "***";
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.clock().instant(), ZoneOffset.UTC);
    }
}
