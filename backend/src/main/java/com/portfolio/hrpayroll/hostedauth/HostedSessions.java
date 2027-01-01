package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Session creation and revocation with their audit events in ONE database transaction: if the audit row cannot be written, the
 * session is not created (or not revoked). Audit summaries carry the session id only: no cookie value, token, secret or subject.
 * A plain class (not a bean); see {@link IdentityLinkStore}.
 */
public class HostedSessions {
    /** {@code replacedTransactionId}: for a step-up, the transaction of the session that started it (its proof cookie is now spent). */
    public record Issued(String proof, UUID sessionId, UUID replacedTransactionId) {}

    private final SessionStore sessions;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final String issuer;
    private final EmployeeInvitationStore invitations;

    private StepUpTokens stepUp;
    /** Hosted wiring: a step-up's provider tokens end when its session does. */
    public HostedSessions withStepUp(StepUpTokens tokens) {
        this.stepUp = tokens;
        return this;
    }

    public HostedSessions(SessionStore sessions, AuditService audit, TransactionTemplate tx, String issuer) {
        this(sessions, audit, tx, issuer, null);
    }

    /** With invitations: the first sign-in through a link an Admin's invitation bound is recorded (and audited) in the same transaction. */
    public HostedSessions(SessionStore sessions, AuditService audit, TransactionTemplate tx, String issuer, EmployeeInvitationStore invitations) {
        this.sessions = sessions;
        this.audit = audit;
        this.tx = tx;
        this.issuer = issuer;
        this.invitations = invitations;
    }

    /** Issues the session and writes SIGN_IN atomically. Empty if the store refuses (cancelled, deadline, link, account, duplicate). */
    public Optional<Issued> signIn(UUID loginTransactionId, UUID identityLinkId, String binder, String attempt) {
        return issue(loginTransactionId, identityLinkId, binder, attempt, null, null);
    }

    private volatile Runnable beforeIssue = () -> {};
    private volatile Runnable afterLocked = () -> {};

    /** TEST SEAMS (never set in production): a hook just before the issuing transaction starts, and one inside it once its rows are locked. */
    public void hooksForTest(Runnable beforeIssue, Runnable afterLocked) {
        this.beforeIssue = beforeIssue;
        this.afterLocked = afterLocked;
    }

    /**
     * Issues the session for a STEP-UP: the same as {@link #signIn}, but the session that started the step-up must still be live for the
     * same account, checked and share-locked INSIDE the issuing transaction. A logout, suspension or revocation of that session either commits
     * first (nothing is issued) or waits for this transaction to finish; it can never fall between the check and the issuance.
     */
    public Optional<Issued> signInStepUp(UUID loginTransactionId, UUID identityLinkId, String binder, String attempt, UUID initiatingSessionId,
                                         UUID initiatingAccountId) {
        return issue(loginTransactionId, identityLinkId, binder, attempt, java.util.Objects.requireNonNull(initiatingSessionId),
                java.util.Objects.requireNonNull(initiatingAccountId));
    }

    private Optional<Issued> issue(UUID loginTransactionId, UUID identityLinkId, String binder, String attempt, UUID initiatingSessionId,
                                   UUID initiatingAccountId) {
        beforeIssue.run();
        return tx.execute(status -> {
            if (!sessions.lockForIssue(loginTransactionId)) return Optional.<Issued>empty();     // first lock: cancellation takes the same one
            if (initiatingSessionId != null && !sessions.isLive(initiatingSessionId, initiatingAccountId, issuer, true)) return Optional.<Issued>empty();
            afterLocked.run();
            Optional<String> proof = sessions.issue(loginTransactionId, identityLinkId, binder, attempt, initiatingSessionId);
            if (proof.isEmpty()) return Optional.<Issued>empty();
            SessionStore.Resolved who = sessions.resolve(binder, attempt, proof.get(), issuer).orElseThrow(() -> new IllegalStateException("session not readable"));
            audit.record(Actor.user(who.userIdentityId(), who.role().name()), "SIGN_IN", "USER_IDENTITY", who.userIdentityId(),
                    Map.<String, Object>of("sessionId", who.sessionId().toString()));
            if (invitations != null && invitations.markAccepted(who.identityLinkId())) {
                audit.record(Actor.user(who.userIdentityId(), who.role().name()), "EMPLOYEE_ACCESS_ACCEPTED", "USER_IDENTITY", who.userIdentityId(),
                        Map.<String, Object>of("linkId", who.identityLinkId().toString()));
            }
            UUID replaced = initiatingSessionId == null ? null : sessions.transactionOf(initiatingSessionId).orElse(null);
            return Optional.of(new Issued(proof.get(), who.sessionId(), replaced));
        });
    }

    /** The end times of a live session (see {@link SessionStore#timing}); read only, never activity. */
    public java.util.Optional<SessionStore.Timing> timing(java.util.UUID sessionId) {
        return sessions.timing(sessionId);
    }

    /** Whether the session is still live for this account (see {@link SessionStore#isLive}). */
    public boolean isLive(UUID sessionId, UUID accountId) {
        return sessions.isLive(sessionId, accountId, issuer);
    }

    /**
     * Ends the browser's current sign-in, named by the binder of its secret, in ONE database transaction with a SIGN_OUT audit event per
     * revoked session: its login transactions are cancelled (so one still in flight produces nothing) and their live sessions revoked. If any
     * audit row cannot be written, nothing changes. Used by sign-out and by the next sign-in start.
     *
     * @return whether a session was revoked
     */
    public boolean signOut(String binder) {
        List<SessionStore.Revoked> revoked = tx.execute(status -> {
            List<SessionStore.Revoked> done = new ArrayList<>();
            // Twice: the second pass sees a step-up transaction or session committed while the first waited for a row lock.
            for (int pass = 0; pass < 2; pass++) {
                sessions.cancelForBinder(binder);
                done.addAll(sessions.revokeLiveForBinder(binder));
            }
            for (SessionStore.Revoked r : done) {
                audit.record(Actor.user(r.userIdentityId(), r.role().name()), "SIGN_OUT", "USER_IDENTITY", r.userIdentityId(),
                        Map.<String, Object>of("sessionId", r.sessionId().toString()));
            }
            return done;
        });
        if (stepUp != null) revoked.forEach(r -> stepUp.drop(r.sessionId()));
        return !revoked.isEmpty();
    }
}
