package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseCookie;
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

    /**
     * Sign-out for one browser, in ONE transaction with a SIGN_OUT audit event per revoked session: every live session it presented, and
     * whatever the login its binder cookie belongs to has produced or could still produce. A transaction nothing has used yet is consumed;
     * one consumed with no session yet (the code exchange is in flight) gets an already revoked session, so the issuance finds it taken.
     * That last step needs a presented session with an ACTIVE link to attribute the row to; without one only the marker cookie stands
     * between the browser and the late session. If any audit row cannot be written, nothing changes.
     *
     * @return whether anything was revoked
     */
    public boolean signOut(List<String> cookieValues, String binder) {
        List<SessionStore.Revoked> revoked = tx.execute(status -> {
            List<SessionStore.Revoked> done = new ArrayList<>();
            UUID blockedId = null;                                                          // a placeholder, not a session that existed
            // Presented sessions first (in a fixed order): this waits for a step-up that holds its initiating session, whose new session the binder then finds.
            cookieValues.stream().sorted().forEach(c -> sessions.revokeLive(c).ifPresent(done::add));
            if (binder != null) {
                // Consumed just now: no callback can use it any more. Already consumed: a callback may be about to issue its session.
                List<SessionStore.Ranked> candidates = sessions.consumeForSignOut(binder) ? List.of() : sessions.rank(cookieValues);
                for (SessionStore.Ranked presented : candidates) {                          // newest first
                    Optional<SessionStore.Revoked> blocked = sessions.blockPendingForBinder(binder, presented.identityLinkId());
                    if (blocked.isPresent()) {
                        done.add(blocked.get());
                        blockedId = blocked.get().sessionId();
                        break;
                    }
                }
                done.addAll(sessions.revokeLiveForBinder(binder));                           // also one whose issuance committed while we waited
            }
            for (SessionStore.Revoked r : done) {
                // Blocking a sign-in that has no session is not a sign-out: the account it would have been for is not known.
                String action = r.sessionId().equals(blockedId) ? "PENDING_SIGN_IN_BLOCKED" : "SIGN_OUT";
                audit.record(Actor.user(r.userIdentityId(), r.role().name()), action, "USER_IDENTITY", r.userIdentityId(),
                        Map.<String, Object>of("sessionId", r.sessionId().toString()));
            }
            return done;
        });
        if (stepUp != null) revoked.forEach(r -> stepUp.drop(r.sessionId()));
        return !revoked.isEmpty();
    }

    /** The presented cookie values that are sessions, live or dead, newest first (see {@link SessionStore#rank}). */
    List<SessionStore.Ranked> known(List<String> cookieValues) {
        return sessions.rank(cookieValues);
    }

    /** The account of the newest cookie this request presented, or null if that is not a known session. */
    UUID newestAccount(HttpServletRequest request, byte[] key) {
        String newest = SessionCookies.select(request, sessions, key).newest();
        if (newest == null) return null;
        String hash = OpaqueValue.hash(newest);
        return sessions.rank(List.of(newest)).stream().filter(r -> r.tokenHash().equals(hash)).map(SessionStore.Ranked::userIdentityId).findFirst().orElse(null);
    }

    /** The marker cookie a sign-out answers this request with, if it presented anything to stamp it from (see {@link SessionCookies}). */
    Optional<ResponseCookie> signOutMarker(HttpServletRequest request, byte[] key) {
        return SessionCookies.signOutMarker(request, sessions, key);
    }
}
