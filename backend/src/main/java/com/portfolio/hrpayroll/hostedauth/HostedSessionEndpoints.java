package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.employee.MeView;
import com.portfolio.hrpayroll.identity.Role;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
        var answer = ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store");
        // Only for the application's own page: a cross-site link to this address must not sign anyone out.
        if ("same-origin".equals(request.getHeader("Sec-Fetch-Site"))) {
            sessions.signOutMarker(request, settings.csrfKey()).ifPresent(m -> answer.header(HttpHeaders.SET_COOKIE, m.toString()));
        }
        return answer.body(Map.of("logoutUrl", settings.logoutUrl()));
    }

    /**
     * Revokes first: every session this browser presented and the one its current login would produce, each with its SIGN_OUT audit,
     * atomically; only then is the logout URL returned, with a marker cookie that outranks the sign-ins this request presented. No cookie
     * is deleted (see {@link HostedAuthEndpoints}): this answer can arrive after the browser already holds a newer session.
     */
    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest request) {
        if (request.getAttribute(HostedSessionFilter.SESSION_ATTRIBUTE) == null) return logoutWithoutSession(request);
        Optional<ResponseCookie> marker;
        try {
            marker = sessions.signOutMarker(request, settings.csrfKey());
            // false means another request already revoked it: still a successful logout
            sessions.signOut(SessionCookies.sessionValues(request), SessionCookies.binder(request));
        } catch (RuntimeException e) {
            return logoutFailed();
        }
        var answer = ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store");
        marker.ifPresent(m -> answer.header(HttpHeaders.SET_COOKIE, m.toString()));
        return answer.body(Map.of("logoutUrl", settings.logoutUrl()));
    }

    /**
     * Sign-out when the newest cookie no longer authenticates (the chain lets this one path through to here; the filter has checked the
     * origin). The answer is 401 and carries the marker. Older sessions the browser still holds may be live: they are revoked only if the
     * page proves it holds the CSRF token of one of the presented sessions, and never if the newest is another account's than the page's.
     */
    private ResponseEntity<?> logoutWithoutSession(HttpServletRequest request) {
        Optional<ResponseCookie> marker;
        try {
            UUID newest = sessions.newestAccount(request, settings.csrfKey());
            if (newest != null && !newest.toString().equals(request.getHeader(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER))) {
                return problem(HttpStatus.CONFLICT, "The signed-in account in this browser is not the one this page was opened for.",
                        HostedSessionFilter.ACCOUNT_CHANGED_PROBLEM_TYPE, Optional.empty());
            }
            marker = sessions.signOutMarker(request, settings.csrfKey());
            List<String> values = SessionCookies.sessionValues(request);
            String token = request.getHeader(HostedSessionFilter.CSRF_HEADER);
            if (token != null && sessions.known(values).stream().anyMatch(r -> CsrfTokens.matches(settings.csrfKey(), r.sessionId(), token))) {
                sessions.signOut(values, SessionCookies.binder(request));
            }
        } catch (RuntimeException e) {
            return logoutFailed();
        }
        return problem(HttpStatus.UNAUTHORIZED, "Authentication is required.", null, marker);
    }

    private static ResponseEntity<?> problem(HttpStatus status, String detail, String type, Optional<ResponseCookie> cookie) {
        var body = GlobalExceptionHandler.problem(status, status.getReasonPhrase(), detail, null);
        if (type != null) body.setType(URI.create(type));
        var answer = ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).header(HttpHeaders.CACHE_CONTROL, "no-store");
        cookie.ifPresent(c -> answer.header(HttpHeaders.SET_COOKIE, c.toString()));
        return answer.body(body);
    }

    private static ResponseEntity<?> logoutFailed() {
        log.warn("hosted logout failed");                        // nothing was revoked: the user can retry
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Sign-out could not be completed.", null, Optional.empty());
    }
}
