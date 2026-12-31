package com.portfolio.hrpayroll.hostedauth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * HTTP adapter for the hosted login. Deliberately NOT a stereotype bean: component scanning cannot register it, so the running
 * application exposes nothing. A test registers it explicitly (standalone MockMvc); the later enabling step wires it behind the
 * hosted readiness checks. Cookies: opaque values only, __Host- prefix, Secure, HttpOnly; the binder is Lax (it must survive the
 * cross-site return from the provider), the session is Strict.
 *
 * <p>Each sign-in's session cookie has its own name (see {@link SessionCookies}), so a late answer can neither overwrite nor delete a
 * newer session. Browsers apply Set-Cookie by name, so no response here deletes a cookie; only /api/auth/me expires cookies strictly
 * older than the newest. A cookie that is left behind grants nothing: sessions are checked against the database on every request, and
 * a login transaction can be consumed only once.
 */
@RequestMapping("/api/auth/hosted")
public class HostedAuthEndpoints {
    public static final String BINDER_COOKIE = "__Host-hrp_tx";
    /** Every session cookie (and marker) is named with this prefix plus 16 random characters. */
    public static final String SESSION_COOKIE_PREFIX = SessionCookies.PREFIX;
    private static final Logger log = LoggerFactory.getLogger(HostedAuthEndpoints.class);
    static final String FAILED_PATH = "/signin/error";

    private final HostedLoginService service;

    public HostedAuthEndpoints(HostedLoginService service) {
        this.service = service;
    }

    @GetMapping("/login")
    public ResponseEntity<Void> login(@RequestParam(name = "return_path", required = false) String returnPath) {
        try {
            HostedLoginService.Started s = service.start(returnPath);
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, s.authorizationUrl().toString())
                    .header(HttpHeaders.SET_COOKIE, cookie(BINDER_COOKIE, s.binderCookieValue(), "Lax", Duration.ofMinutes(10)).toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        } catch (RuntimeException e) {
            log.warn("hosted login start failed");
            return redirect(FAILED_PATH);
        }
    }

    @GetMapping("/callback")
    public ResponseEntity<Void> callback(HttpServletRequest request) {
        HostedLoginService.Outcome outcome;
        try {
            outcome = service.callback(values(request, "code"), values(request, "state"), request.getParameter("error") != null,
                    cookies(request, BINDER_COOKIE));
        } catch (RuntimeException e) {
            log.warn("hosted login callback failed");               // no exception object: its message could echo input
            outcome = new HostedLoginService.Failed();
        }
        // No outcome touches the binder cookie: by now it may belong to a newer login.
        if (outcome instanceof HostedLoginService.SignedIn ok) {
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, ok.returnPath())
                    .header(HttpHeaders.SET_COOKIE, SessionCookies.session(ok.sessionCookieValue()).toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        }
        if (outcome instanceof HostedLoginService.NotAuthorized refused) {
            return redirect("/signin/not-authorized", refused.abandonedStartedAt());   // no subject in the URL, fragment or otherwise
        }
        return redirect(FAILED_PATH, outcome instanceof HostedLoginService.Failed f ? f.abandonedStartedAt() : null);
    }

    /** A consumed ordinary sign-in that did not succeed still outranks the sign-ins started before it: a marker cookie says so. */
    private ResponseEntity<Void> redirect(String location, Instant abandonedStartedAt) {
        ResponseEntity<Void> plain = redirect(location);
        if (abandonedStartedAt == null) return plain;
        return ResponseEntity.status(plain.getStatusCode()).headers(plain.getHeaders())
                .header(HttpHeaders.SET_COOKIE, service.marker(abandonedStartedAt).toString()).build();
    }

    private static ResponseEntity<Void> redirect(String location) {
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, location)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }

    static ResponseCookie cookie(String name, String value, String sameSite, Duration maxAge) {
        return ResponseCookie.from(name, value).httpOnly(true).secure(true).path("/").sameSite(sameSite).maxAge(maxAge).build();
    }

    private static List<String> values(HttpServletRequest request, String name) {
        String[] v = request.getParameterValues(name);
        return v == null ? List.of() : Arrays.asList(v);
    }

    private static List<String> cookies(HttpServletRequest request, String name) {
        Cookie[] all = request.getCookies();
        return all == null ? List.of() : Arrays.stream(all).filter(c -> name.equals(c.getName())).map(Cookie::getValue).toList();
    }
}
