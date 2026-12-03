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

    public HostedSessions(SessionStore sessions, AuditService audit, TransactionTemplate tx, String issuer) {
        this.sessions = sessions;
        this.audit = audit;
        this.tx = tx;
        this.issuer = issuer;
    }

    /** Issues the session and writes SIGN_IN atomically. Empty if the store refuses (deadline, link, account, duplicate). */
    public Optional<Issued> signIn(UUID loginTransactionId, UUID identityLinkId) {
        return tx.execute(status -> {
            Optional<String> cookie = sessions.issue(loginTransactionId, identityLinkId);
            if (cookie.isEmpty()) return Optional.<Issued>empty();
            SessionStore.Resolved who = sessions.resolve(cookie.get(), issuer).orElseThrow(() -> new IllegalStateException("session not readable"));
            audit.record(Actor.user(who.userIdentityId(), who.role().name()), "SIGN_IN", "USER_IDENTITY", who.userIdentityId(),
                    Map.<String, Object>of("sessionId", who.sessionId().toString()));
            return Optional.of(new Issued(cookie.get(), who.sessionId()));
        });
    }

    /** Revokes the session (LOGOUT) and writes SIGN_OUT atomically. False if there was nothing live to revoke. */
    public boolean signOut(String cookieValue, SessionStore.Resolved who) {
        Boolean revoked = tx.execute(status -> {
            if (!sessions.revoke(cookieValue, "LOGOUT")) return false;
            audit.record(Actor.user(who.userIdentityId(), who.role().name()), "SIGN_OUT", "USER_IDENTITY", who.userIdentityId(),
                    Map.<String, Object>of("sessionId", who.sessionId().toString()));
            return true;
        });
        return Boolean.TRUE.equals(revoked);
    }
}
