package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.employee.MeView;
import com.portfolio.hrpayroll.identity.Role;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * GET /api/auth/me, the CSRF-protected POST /api/auth/logout and GET /api/auth/hosted/provider-logout for hosted mode. Not a
 * stereotype bean (see {@link HostedAuthEndpoints}). All run behind {@link HostedSessionFilter}, which has already authenticated
 * the caller and enforced origin and CSRF. The security chain requires authentication for these paths except
 * /api/auth/hosted/**, which is open: provider-logout is for a browser whose app session is already gone.
 */
@RequestMapping("/api/auth")
public class HostedSessionEndpoints {
    /** The stable problem type the SPA keys on when provider-logout is asked for while still signed in. */
    public static final String SESSION_LIVE_PROBLEM_TYPE = "urn:hrpayroll:problem:session-live";
    /** A 401 that did end the browser's sign-in. No other 401 lets the SPA call it signed out. */
    public static final String SIGNED_OUT_PROBLEM_TYPE = "urn:hrpayroll:problem:signed-out";
    /** A 401 of this application that ended nothing: the request named no sign-in. Any other 401 says nothing either way. */
    public static final String NOTHING_TO_END_PROBLEM_TYPE = "urn:hrpayroll:problem:nothing-to-end";
    /** The browser's sign-in marker is no longer the one the request was made for: a later Sign in was clicked. Nothing was changed. */
    public static final String ATTEMPT_CHANGED_PROBLEM_TYPE = "urn:hrpayroll:problem:attempt-changed";
    /**
     * Sent by the SPA on a repeated or follow-up sign-out: the marker it means to sign out. Cookies are attached when a request is sent, so
     * only the server can tell, for certain, that they still belong to that sign-in. Optional; it can only make a request do less.
     */
    public static final String EXPECTED_ATTEMPT_HEADER = "X-Expected-Attempt";
    /** {@link MeView} plus the CSRF token of this session, which the page keeps in memory only. */
    public record HostedMe(UUID userId, Role role, String displayName, UUID employeeId, String employeeNo, String csrfToken) {}

    private static final Logger log = LoggerFactory.getLogger(HostedSessionEndpoints.class);

    private final HostedSessions sessions;
    private final MeService me;
    private final HostedAuthSettings settings;

    public HostedSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings settings) {
        this.sessions = sessions;
        this.me = me;
        this.settings = settings;
    }

    @GetMapping("/me")
    public ResponseEntity<HostedMe> me(HttpServletRequest request) {
        HostedSessionFilter.HostedSession s = (HostedSessionFilter.HostedSession) request.getAttribute(HostedSessionFilter.SESSION_ATTRIBUTE);
        if (s == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        MeView who = me.forUser(s.resolved().userIdentityId());
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(new HostedMe(who.userId(), who.role(), who.displayName(),
                who.employeeId(), who.employeeNo(), CsrfTokens.forSession(settings.csrfKey(), s.resolved().sessionId())));
    }

    /**
     * When this session ends, for the SPA's warnings: the idle end (30 minutes after the last activity) and the absolute end, plus the server's
     * clock so the browser does not trust its own. Never counts as activity (see {@link HostedSessionFilter#TIMING_PATH}), so it can be polled.
     */
    @GetMapping("/session")
    public ResponseEntity<?> timing(HttpServletRequest request) {
        HostedSessionFilter.HostedSession s = (HostedSessionFilter.HostedSession) request.getAttribute(HostedSessionFilter.SESSION_ATTRIBUTE);
        if (s == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        return sessions.timing(s.resolved().sessionId())
                .<ResponseEntity<?>>map(t -> ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of(
                        "idleExpiresAt", t.idleExpiresAt().toInstant().toString(), "absoluteExpiresAt", t.absoluteExpiresAt().toInstant().toString(),
                        "serverTime", t.serverTime().toInstant().toString(), "idleTimeoutSeconds", SessionStore.IDLE.toSeconds())))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
    }

    /**
     * "Stay signed in": an explicit, CSRF-protected sign of activity. The filter has already recorded it (this is an unsafe request without the
     * background marker); this returns the new end times. It cannot extend the absolute end or revive an expired or revoked session: those never
     * reach here, because the filter would not have authenticated them.
     */
    @PostMapping("/activity")
    public ResponseEntity<?> activity(HttpServletRequest request) {
        return timing(request);
    }

    /**
     * Where to finish signing out at the provider once the app session has already ended (expired, revoked, or a logout whose response was
     * lost). The URL is built from configuration only: no parameter is read, so a caller cannot choose a destination. With a live session it
     * answers 409 and gives no URL, so the CSRF-protected POST /logout stays the only way to end one. Never counts as activity (see
     * {@link HostedSessionFilter#PROVIDER_LOGOUT_PATH}).
     */
    @GetMapping("/hosted/provider-logout")
    public ResponseEntity<?> providerLogout(HttpServletRequest request) {
        if (request.getAttribute(HostedSessionFilter.SESSION_ATTRIBUTE) != null) {
            var problem = GlobalExceptionHandler.problem(HttpStatus.CONFLICT, "Conflict", "An application session is still signed in.", null);
            problem.setType(URI.create(SESSION_LIVE_PROBLEM_TYPE));
            return ResponseEntity.status(HttpStatus.CONFLICT).header(HttpHeaders.CACHE_CONTROL, "no-store").body(problem);
        }
        if (attemptChanged(request)) return attemptChanged();
        // Only for the application's own page: a cross-site link to this address must not sign anyone out.
        if (HostedAuthEndpoints.sameOrigin(request)) {
            try {
                endCurrentSignIn(request);
            } catch (RuntimeException e) {
                return logoutFailed();
            }
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of("logoutUrl", settings.logoutUrl()));
    }

    /**
     * Revokes first: every session of the browser's current sign-in, each with its SIGN_OUT audit, atomically, and cancels that sign-in so one
     * still in flight produces nothing; only then is the logout URL returned. With a live session the filter has already checked origin, account
     * and CSRF token. Without one the answer is 401 and the same is done on the authority of the origin check and the Strict secret cookie,
     * which names only this browser's current sign-in. The secret is never rewritten here (this answer can arrive after a newer start); only
     * the proofs this request presented are expired.
     */
    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest request) {
        if (attemptChanged(request)) return attemptChanged();
        boolean ended;
        try {
            ended = endCurrentSignIn(request);           // nothing left to revoke is still a successful logout
        } catch (RuntimeException e) {
            return logoutFailed();
        }
        boolean signedIn = request.getAttribute(HostedSessionFilter.SESSION_ATTRIBUTE) != null;
        var answer = ResponseEntity.status(signedIn ? HttpStatus.OK : HttpStatus.UNAUTHORIZED).header(HttpHeaders.CACHE_CONTROL, "no-store");
        SessionCookies.expirePresentedProofs(request).forEach(c -> answer.header(HttpHeaders.SET_COOKIE, c));
        if (signedIn) return answer.body(Map.of("logoutUrl", settings.logoutUrl()));
        var problem = GlobalExceptionHandler.problem(HttpStatus.UNAUTHORIZED, HttpStatus.UNAUTHORIZED.getReasonPhrase(), "Authentication is required.", null);
        problem.setType(URI.create(ended ? SIGNED_OUT_PROBLEM_TYPE : NOTHING_TO_END_PROBLEM_TYPE));
        return answer.contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }

    /** @return false if the request named no sign-in (no single secret cookie), so nothing could be ended */
    private boolean endCurrentSignIn(HttpServletRequest request) {
        Optional<String> secret = SessionCookies.presentedSecret(request);
        secret.ifPresent(s -> sessions.signOut(SessionCookies.binderFor(settings.csrfKey(), s)));
        return secret.isPresent();
    }

    private static boolean attemptChanged(HttpServletRequest request) {
        String expected = request.getHeader(EXPECTED_ATTEMPT_HEADER);
        return expected != null && !expected.equals(SessionCookies.presentedAttempt(request).orElse(null));
    }

    private static ResponseEntity<?> attemptChanged() {
        var problem = GlobalExceptionHandler.problem(HttpStatus.CONFLICT, "Conflict", "A later sign-in was started in this browser.", null);
        problem.setType(URI.create(ATTEMPT_CHANGED_PROBLEM_TYPE));
        return ResponseEntity.status(HttpStatus.CONFLICT).header(HttpHeaders.CACHE_CONTROL, "no-store").body(problem);
    }

    private static ResponseEntity<?> logoutFailed() {
        log.warn("hosted logout failed");                        // nothing was revoked: the user can retry
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).contentType(MediaType.APPLICATION_PROBLEM_JSON).header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(GlobalExceptionHandler.problem(HttpStatus.INTERNAL_SERVER_ERROR, HttpStatus.INTERNAL_SERVER_ERROR.getReasonPhrase(),
                        "Sign-out could not be completed.", null));
    }
}
