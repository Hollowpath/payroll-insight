package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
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
    public record Issued(String cookieValue, UUID sessionId) {}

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

    /** Issues the session and writes SIGN_IN atomically. Empty if the store refuses (deadline, link, account, duplicate). */
    public Optional<Issued> signIn(UUID loginTransactionId, UUID identityLinkId) {
        return signIn(loginTransactionId, identityLinkId, null, null);
    }

    private volatile Runnable beforeIssue = () -> {};
    private volatile Runnable afterInitiatorLocked = () -> {};

    /** TEST SEAMS (never set in production): a hook just before the issuing transaction starts, and one inside it once the initiating session is locked. */
    public void hooksForTest(Runnable beforeIssue, Runnable afterInitiatorLocked) {
        this.beforeIssue = beforeIssue;
        this.afterInitiatorLocked = afterInitiatorLocked;
    }

    /**
     * Issues the session for a STEP-UP: the same as {@link #signIn(UUID, UUID)}, but the session that started the step-up must still be live for the
     * same account, checked and share-locked INSIDE the issuing transaction. A logout, suspension or revocation of that session either commits
     * first (nothing is issued) or waits for this transaction to finish; it can never fall between the check and the issuance.
     */
    public Optional<Issued> signInStepUp(UUID loginTransactionId, UUID identityLinkId, UUID initiatingSessionId, UUID initiatingAccountId) {
        return signIn(loginTransactionId, identityLinkId, java.util.Objects.requireNonNull(initiatingSessionId), java.util.Objects.requireNonNull(initiatingAccountId));
    }

    private Optional<Issued> signIn(UUID loginTransactionId, UUID identityLinkId, UUID initiatingSessionId, UUID initiatingAccountId) {
        beforeIssue.run();
        return tx.execute(status -> {
            if (initiatingSessionId != null) {
                if (!sessions.isLive(initiatingSessionId, initiatingAccountId, issuer, true)) return Optional.<Issued>empty();
                afterInitiatorLocked.run();
            }
            Optional<String> cookie = sessions.issue(loginTransactionId, identityLinkId);
            if (cookie.isEmpty()) return Optional.<Issued>empty();
            SessionStore.Resolved who = sessions.resolve(cookie.get(), issuer).orElseThrow(() -> new IllegalStateException("session not readable"));
            audit.record(Actor.user(who.userIdentityId(), who.role().name()), "SIGN_IN", "USER_IDENTITY", who.userIdentityId(),
                    Map.<String, Object>of("sessionId", who.sessionId().toString()));
            if (invitations != null && invitations.markAccepted(who.identityLinkId())) {
                audit.record(Actor.user(who.userIdentityId(), who.role().name()), "EMPLOYEE_ACCESS_ACCEPTED", "USER_IDENTITY", who.userIdentityId(),
                        Map.<String, Object>of("linkId", who.identityLinkId().toString()));
            }
            return Optional.of(new Issued(cookie.get(), who.sessionId()));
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

    /** Revokes the session (LOGOUT) and writes SIGN_OUT atomically. False if there was nothing live to revoke. */
    public boolean signOut(String cookieValue, SessionStore.Resolved who) {
        Boolean revoked = tx.execute(status -> {
            if (!sessions.revoke(cookieValue, "LOGOUT")) return false;
            audit.record(Actor.user(who.userIdentityId(), who.role().name()), "SIGN_OUT", "USER_IDENTITY", who.userIdentityId(),
                    Map.<String, Object>of("sessionId", who.sessionId().toString()));
            return true;
        });
        if (stepUp != null) stepUp.drop(who.sessionId());
        return Boolean.TRUE.equals(revoked);
    }
}
