package com.portfolio.hrpayroll.hostedauth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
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
 */
@RequestMapping("/api/auth/hosted")
public class HostedAuthEndpoints {
    public static final String BINDER_COOKIE = "__Host-hrp_tx";
    public static final String SESSION_COOKIE = "__Host-hrp_session";
    public static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final Logger log = LoggerFactory.getLogger(HostedAuthEndpoints.class);
    static final String FAILED_PATH = "/signin/error";

    private final HostedLoginService service;

    public HostedAuthEndpoints(HostedLoginService service) {
        this.service = service;
    }

    @GetMapping("/login")
    public ResponseEntity<Void> login(@RequestParam(name = "return_path", required = false) String returnPath,
                                      @RequestParam(name = "step_up", required = false) boolean stepUp) {
        try {
            HostedLoginService.Started s = service.start(returnPath, stepUp);
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, s.authorizationUrl().toString())
                    .header(HttpHeaders.SET_COOKIE, cookie(BINDER_COOKIE, s.binderCookieValue(), "Lax", Duration.ofMinutes(10)).toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        } catch (RuntimeException e) {
            log.warn("hosted login start failed");
            return redirect(FAILED_PATH, null);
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
        // The binder cookie is cleared on every outcome.
        String clearBinder = cookie(BINDER_COOKIE, "", "Lax", Duration.ZERO).toString();
        if (outcome instanceof HostedLoginService.SignedIn ok) {
            ResponseCookie session = cookie(SESSION_COOKIE, ok.sessionCookieValue(), "Strict", SessionStore.LIFETIME);
            ResponseCookie csrf = ResponseCookie.from(CSRF_COOKIE, ok.csrfToken()).secure(true).path("/").sameSite("Strict")
                    .maxAge(SessionStore.LIFETIME).build();      // readable by the SPA (not HttpOnly) so it can echo it in a header
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, ok.returnPath())
                    .header(HttpHeaders.SET_COOKIE, clearBinder).header(HttpHeaders.SET_COOKIE, session.toString())
                    .header(HttpHeaders.SET_COOKIE, csrf.toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        }
        if (outcome instanceof HostedLoginService.NotAuthorized) {
            return redirect("/signin/not-authorized", clearBinder);       // no subject in the URL, fragment or otherwise
        }
        return redirect(FAILED_PATH, clearBinder);
    }

    private static ResponseEntity<Void> redirect(String location, String setCookie) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, location)
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
        if (setCookie != null) b.header(HttpHeaders.SET_COOKIE, setCookie);
        return b.build();
    }

    private static ResponseCookie cookie(String name, String value, String sameSite, Duration maxAge) {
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
