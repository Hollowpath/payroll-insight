package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import com.portfolio.hrpayroll.security.AppAuthentication;
import com.portfolio.hrpayroll.security.AppPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Hosted-mode authentication, once per request. The identity comes ONLY from the opaque session cookie, re-checked in PostgreSQL
 * every time (session unrevoked and unexpired, link ACTIVE and of this issuer and account, account active); role and employee id
 * come from the database. The Authorization header is never read, so a bearer token cannot grant access in this mode. CSRF
 * protection for unsafe methods: the configured same origin first, then the session-bound token in X-XSRF-TOKEN. A plain class
 * (not a bean), registered only by the hosted chain.
 */
public class HostedSessionFilter extends OncePerRequestFilter {
    public static final String SESSION_ATTRIBUTE = HostedSessionFilter.class.getName() + ".session";
    public static final String CSRF_HEADER = "X-XSRF-TOKEN";
    /** Stable, machine-readable problem types: the SPA keys on these, never on the human text. */
    public static final String CSRF_PROBLEM_TYPE = "urn:hrpayroll:problem:csrf-refused";
    public static final String ORIGIN_PROBLEM_TYPE = "urn:hrpayroll:problem:origin-refused";
    /**
     * Sent by the SPA on its own periodic checks (not on anything the person did): such a request is authenticated as usual but does NOT count as
     * activity, so background polling can never keep an abandoned session alive. Honoured on safe methods only.
     */
    public static final String BACKGROUND_HEADER = "X-Background-Poll";
    /** Reading the session's end times is never activity, whatever the caller sends. */
    public static final String TIMING_PATH = "/api/auth/session";
    /** Asking where to finish a provider sign-out is never activity either: it must not keep alive the session it reports. */
    public static final String PROVIDER_LOGOUT_PATH = "/api/auth/hosted/provider-logout";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    /** The raw cookie is kept in the request only so logout can revoke by it; it is never logged or exposed in a response. */
    public record HostedSession(String cookieValue, SessionStore.Resolved resolved) {}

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
            refuse(response, ORIGIN_PROBLEM_TYPE, "The request origin is not allowed.");
            return;
        }
        HostedSession session = null;
        List<String> cookies = request.getCookies() == null ? List.of() : Arrays.stream(request.getCookies())
                .filter(c -> HostedAuthEndpoints.SESSION_COOKIE.equals(c.getName())).map(Cookie::getValue).toList();
        if (cookies.size() == 1) {
            Optional<SessionStore.Resolved> resolved = sessions.resolve(cookies.get(0), settings.issuer());
            if (resolved.isPresent()) session = new HostedSession(cookies.get(0), resolved.get());
        }
        if (!cookies.isEmpty() && session == null) {
            // A cookie that no longer authenticates (expired, revoked, link or account changed) is cleared.
            response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(HostedAuthEndpoints.SESSION_COOKIE, "").httpOnly(true).secure(true)
                    .path("/").sameSite("Strict").maxAge(Duration.ZERO).build().toString());
        }
        if (unsafe && session != null && !CsrfTokens.matches(settings.csrfKey(), session.resolved().sessionId(), request.getHeader(CSRF_HEADER))) {
            refuse(response, CSRF_PROBLEM_TYPE, "The CSRF token is missing or invalid.");
            return;
        }
        if (session != null && countsAsActivity(request, unsafe)) sessions.touch(session.resolved().sessionId());   // after the CSRF check: a refused request is not activity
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

    private static boolean countsAsActivity(HttpServletRequest request, boolean unsafe) {
        String path = request.getRequestURI();
        if (TIMING_PATH.equals(path) || PROVIDER_LOGOUT_PATH.equals(path)) return false;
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

    private void refuse(HttpServletResponse response, String type, String detail) throws IOException {
        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        var problem = GlobalExceptionHandler.problem(HttpStatus.FORBIDDEN, "Forbidden", detail, null);
        problem.setType(URI.create(type));
        mapper.writeValue(response.getOutputStream(), problem);
    }
}
