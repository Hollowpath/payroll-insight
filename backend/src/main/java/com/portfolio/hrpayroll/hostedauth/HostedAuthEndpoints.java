package com.portfolio.hrpayroll.hostedauth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * HTTP adapter for the hosted login. Deliberately NOT a stereotype bean: component scanning cannot register it, so the running
 * application exposes nothing. A test registers it explicitly (standalone MockMvc); the later enabling step wires it behind the
 * hosted readiness checks. Cookies are described in {@link SessionCookies}: a start writes the secret and the binder, a successful
 * callback adds one proof. A callback that fails writes nothing, and no callback removes anything but the proof a step-up replaces, so
 * an answer arriving late cannot harm a newer sign-in.
 */
@RequestMapping("/api/auth/hosted")
public class HostedAuthEndpoints {
    private static final Logger log = LoggerFactory.getLogger(HostedAuthEndpoints.class);
    static final String FAILED_PATH = "/signin/error";
    static final String SIGN_IN_PATH = "/login";

    private final HostedLoginService service;

    public HostedAuthEndpoints(HostedLoginService service) {
        this.service = service;
    }

    /**
     * Starts a sign-in, and ends the browser's current one. Only for the application's own page: a navigation from anywhere else (or without
     * the header that says so) gets the sign-in screen and changes nothing, so a link cannot sign anyone out. The page also names, in
     * {@code attempt}, the marker it wrote for this click: if the cookie no longer holds that value (a later click, in any tab) or holds
     * none, nothing is changed either. So a session can never be bound to a marker other than its own click's.
     */
    @GetMapping("/login")
    public ResponseEntity<Void> login(@RequestParam(name = "return_path", required = false) String returnPath, HttpServletRequest request) {
        if (!sameOrigin(request)) return redirect(SIGN_IN_PATH);
        String attempt = SessionCookies.presentedAttempt(request).orElse(null);
        if (attempt == null || !List.of(attempt).equals(values(request, "attempt"))) return redirect(SIGN_IN_PATH);
        try {
            HostedLoginService.Started s = service.start(returnPath, SessionCookies.presentedSecret(request).orElse(null), attempt);
            var answer = ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, s.authorizationUrl().toString())
                    .header(HttpHeaders.SET_COOKIE, SessionCookies.secret(s.secretCookieValue()).toString(),
                            SessionCookies.binder(s.binderCookieValue()).toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store");
            SessionCookies.expirePresentedProofs(request).forEach(c -> answer.header(HttpHeaders.SET_COOKIE, c));
            return answer.build();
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
                    cookies(request, SessionCookies.BINDER));
        } catch (RuntimeException e) {
            log.warn("hosted login callback failed");               // no exception object: its message could echo input
            outcome = new HostedLoginService.Failed();
        }
        if (outcome instanceof HostedLoginService.SignedIn ok) {
            var answer = ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, ok.returnPath())
                    .header(HttpHeaders.SET_COOKIE, SessionCookies.proof(ok.transactionId(), ok.proof()).toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store");
            if (ok.replacedTransactionId() != null) {
                answer.header(HttpHeaders.SET_COOKIE, SessionCookies.expiredProof(SessionCookies.proofName(ok.replacedTransactionId())).toString());
            }
            return answer.build();
        }
        // not-authorized carries no subject in the URL, fragment or otherwise
        return redirect(outcome instanceof HostedLoginService.NotAuthorized ? "/signin/not-authorized" : FAILED_PATH);
    }

    /** Sent by the browser itself; a page cannot set it. */
    static boolean sameOrigin(HttpServletRequest request) {
        return "same-origin".equals(request.getHeader("Sec-Fetch-Site"));
    }

    private static ResponseEntity<Void> redirect(String location) {
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, location)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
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
