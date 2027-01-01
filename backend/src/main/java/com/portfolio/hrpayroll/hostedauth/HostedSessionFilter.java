package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import com.portfolio.hrpayroll.security.AppAuthentication;
import com.portfolio.hrpayroll.security.AppPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Hosted-mode authentication, once per request. The identity comes ONLY from the opaque secret and proof cookies together with the sign-in marker (see
 * {@link SessionCookies}), re-checked in PostgreSQL
 * every time (session unrevoked and unexpired, link ACTIVE and of this issuer and account, account active); role and employee id
 * come from the database. The Authorization header is never read, so a bearer token cannot grant access in this mode. CSRF
 * protection for unsafe methods: the configured same origin first, then the session-bound token in X-XSRF-TOKEN. A plain class
 * (not a bean), registered only by the hosted chain.
 *
 * <p>Account binding: the browser's account can change under an open page, so an authenticated API request must name the account it was
 * made for in {@code X-Expected-Account}. A missing or different one is refused (409) before CSRF, activity or anything else.
 */
public class HostedSessionFilter extends OncePerRequestFilter {
    public static final String SESSION_ATTRIBUTE = HostedSessionFilter.class.getName() + ".session";
    public static final String CSRF_HEADER = "X-XSRF-TOKEN";
    /** Stable, machine-readable problem types: the SPA keys on these, never on the human text. */
    public static final String CSRF_PROBLEM_TYPE = "urn:hrpayroll:problem:csrf-refused";
    public static final String ORIGIN_PROBLEM_TYPE = "urn:hrpayroll:problem:origin-refused";
    public static final String ACCOUNT_CHANGED_PROBLEM_TYPE = "urn:hrpayroll:problem:account-changed";
    /** The user id the page was built for (from /api/auth/me). */
    public static final String EXPECTED_ACCOUNT_HEADER = "X-Expected-Account";
    /**
     * Sent by the SPA on its own periodic checks (not on anything the person did): such a request is authenticated as usual but does NOT count as
     * activity, so background polling can never keep an abandoned session alive. Honoured on safe methods only.
     */
    public static final String BACKGROUND_HEADER = "X-Background-Poll";
    /** Reading the session's end times is never activity, whatever the caller sends. */
    public static final String TIMING_PATH = "/api/auth/session";
    /** Asking where to finish a provider sign-out is never activity either: it must not keep alive the session it reports. */
    public static final String PROVIDER_LOGOUT_PATH = "/api/auth/hosted/provider-logout";
    /** A sign-in start is never activity either: a refused one changes nothing, and an accepted one ends the session. */
    private static final String LOGIN_PATH = "/api/auth/hosted/login";
    private static final String ME_PATH = "/api/auth/me";
    private static final String STEP_UP_PATH = "/api/account/email-change/step-up";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    public record HostedSession(SessionStore.Resolved resolved) {}

    private final SessionStore sessions;
    private final HostedAuthSettings settings;
    private final ObjectMapper mapper;

    public HostedSessionFilter(SessionStore sessions, HostedAuthSettings settings, ObjectMapper mapper) {
        this.sessions = sessions;
        this.settings = settings;
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean unsafe = !SAFE_METHODS.contains(request.getMethod());
        if (unsafe && !sameOrigin(request)) {
            refuse(response, HttpStatus.FORBIDDEN, ORIGIN_PROBLEM_TYPE, "The request origin is not allowed.");
            return;
        }
        HostedSession session = authenticate(request);
        if (session != null && needsExpectedAccount(request)
                && !session.resolved().userIdentityId().toString().equals(request.getHeader(EXPECTED_ACCOUNT_HEADER))) {
            refuse(response, HttpStatus.CONFLICT, ACCOUNT_CHANGED_PROBLEM_TYPE, "The signed-in account in this browser is not the one this page was opened for.");
            return;
        }
        if (unsafe && session != null && !CsrfTokens.matches(settings.csrfKey(), session.resolved().sessionId(), request.getHeader(CSRF_HEADER))) {
            refuse(response, HttpStatus.FORBIDDEN, CSRF_PROBLEM_TYPE, "The CSRF token is missing or invalid.");
            return;
        }
        if (session != null && countsAsActivity(request, unsafe, session)) sessions.touch(session.resolved().sessionId());   // after the checks: a refused request is not activity
        SecurityContext previous = SecurityContextHolder.getContext();
        try {
            if (session != null) {
                SessionStore.Resolved r = session.resolved();
                SecurityContext context = new SecurityContextImpl(new AppAuthentication(new AppPrincipal(r.userIdentityId(), r.role(), r.employeeId())));
                SecurityContextHolder.setContext(context);
                request.setAttribute(SESSION_ATTRIBUTE, session);
            }
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    /**
     * Exactly one secret, one attempt marker and a proof that matches both, or no session. Of several matching proofs only the newest session counts: if that one is
     * dead there is no falling back to an older one.
     */
    private HostedSession authenticate(HttpServletRequest request) {
        Optional<String> secret = SessionCookies.presentedSecret(request);
        Map<String, String> proofs = SessionCookies.presentedProofs(request);
        Optional<String> attempt = SessionCookies.presentedAttempt(request);
        if (secret.isEmpty() || attempt.isEmpty() || proofs.isEmpty()) return null;
        String binder = SessionCookies.binderFor(settings.csrfKey(), secret.get());
        return sessions.newest(proofs.values().stream().map(p -> SessionStore.tokenHash(binder, attempt.get(), p)).toList())
                .flatMap(hash -> sessions.resolveHash(hash, settings.issuer())).map(HostedSession::new).orElse(null);
    }

    private static boolean needsExpectedAccount(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (ME_PATH.equals(path) || "/api/auth/mode".equals(path) || path.startsWith("/api/auth/hosted/")) return false;
        if ("/actuator/health".equals(path) || path.startsWith("/actuator/health/")) return false;
        return !("GET".equals(request.getMethod()) && STEP_UP_PATH.equals(path));
    }

    private static boolean countsAsActivity(HttpServletRequest request, boolean unsafe, HostedSession session) {
        String path = request.getRequestURI();
        if (TIMING_PATH.equals(path) || PROVIDER_LOGOUT_PATH.equals(path) || LOGIN_PATH.equals(path)) return false;
        // The step-up cannot carry the expected-account header: a page naming another account (or none), or a request from elsewhere, starts nothing and is not activity.
        if (STEP_UP_PATH.equals(path)) {
            if (!HostedAuthEndpoints.sameOrigin(request)) return false;
            String[] account = request.getParameterValues("account");
            if (account == null || account.length != 1 || !account[0].equals(session.resolved().userIdentityId().toString())) return false;
        }
        return unsafe || request.getHeader(BACKGROUND_HEADER) == null;
    }

    /** Unsafe requests must carry an Origin (or, failing that, a Referer) equal to the configured application origin. */
    private boolean sameOrigin(HttpServletRequest request) {
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null) return settings.appOrigin().equals(origin);
        String referer = request.getHeader(HttpHeaders.REFERER);
        if (referer == null) return false;
        try {
            URI u = URI.create(referer);
            if (u.getScheme() == null || u.getHost() == null) return false;
            String o = u.getScheme() + "://" + u.getHost() + (u.getPort() == -1 ? "" : ":" + u.getPort());
            return settings.appOrigin().equals(o);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void refuse(HttpServletResponse response, HttpStatus status, String type, String detail) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        var problem = GlobalExceptionHandler.problem(status, status.getReasonPhrase(), detail, null);
        problem.setType(URI.create(type));
        mapper.writeValue(response.getOutputStream(), problem);
    }
}
