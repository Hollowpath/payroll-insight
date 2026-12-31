package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.employee.MeView;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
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
    public ResponseEntity<MeView> me(HttpServletRequest request) {
        HostedSessionFilter.HostedSession s = (HostedSessionFilter.HostedSession) request.getAttribute(HostedSessionFilter.SESSION_ATTRIBUTE);
        if (s == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(me.forUser(s.resolved().userIdentityId()));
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
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of("logoutUrl", settings.logoutUrl()));
    }

    /** Revokes the session first (with its SIGN_OUT audit, atomically); only then are the cookies cleared and the logout URL returned. */
    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest request) {
        HostedSessionFilter.HostedSession s = (HostedSessionFilter.HostedSession) request.getAttribute(HostedSessionFilter.SESSION_ATTRIBUTE);
        if (s == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        try {
            sessions.signOut(s.cookieValue(), s.resolved());    // false means another request already revoked it: still a successful logout
        } catch (RuntimeException e) {
            log.warn("hosted logout failed");                    // nothing was revoked, so nothing is cleared: the user can retry
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(GlobalExceptionHandler.problem(HttpStatus.INTERNAL_SERVER_ERROR, "Error", "Sign-out could not be completed.", null));
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.SET_COOKIE, clear(HostedAuthEndpoints.SESSION_COOKIE, true, "Strict"))
                .header(HttpHeaders.SET_COOKIE, clear(HostedAuthEndpoints.CSRF_COOKIE, false, "Strict"))
                .header(HttpHeaders.SET_COOKIE, clear(HostedAuthEndpoints.BINDER_COOKIE, true, "Lax"))
                .body(Map.of("logoutUrl", settings.logoutUrl()));
    }

    private static String clear(String name, boolean httpOnly, String sameSite) {
        return ResponseCookie.from(name, "").httpOnly(httpOnly).secure(true).path("/").sameSite(sameSite).maxAge(Duration.ZERO).build().toString();
    }
}
