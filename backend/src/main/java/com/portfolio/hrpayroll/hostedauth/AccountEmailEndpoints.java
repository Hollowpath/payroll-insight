package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider.Failure;
import com.portfolio.hrpayroll.security.AppPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Login-email changes (hosted mode; see {@link AccountEmailChangeService}). The holder's own routes are under /api/account and need only a
 * signed-in session; the Admin's routes for an Employee or the Officer are under /api/employees/{id}/access, which the URL rules already
 * restrict to the Admin. Not a stereotype bean, like {@link EmployeeAccessEndpoints}.
 */
@RequestMapping("/api")
public class AccountEmailEndpoints {
    public record ChangeRequest(String newEmail) {}
    public record ConfirmRequest(String code) {}

    private final AccountEmailChangeService service;
    private final HostedLoginService login;

    public AccountEmailEndpoints(AccountEmailChangeService service, HostedLoginService login) {
        this.login = login;
        this.service = service;
    }

    // ---- the holder's own change --------------------------------------------------------------------------------------

    @GetMapping("/account/email-change")
    public ResponseEntity<?> own(@AuthenticationPrincipal AppPrincipal caller, HttpServletRequest http) {
        return run(() -> service.viewOwn(caller, sessionId(http)));
    }

    @PostMapping("/account/email-change")
    public ResponseEntity<?> startOwn(@AuthenticationPrincipal AppPrincipal caller, @RequestBody ChangeRequest request, HttpServletRequest http) {
        return run(() -> service.startOwn(caller, request.newEmail()));
    }

    @PostMapping("/account/email-change/confirm")
    public ResponseEntity<?> confirm(@AuthenticationPrincipal AppPrincipal caller, @RequestBody ConfirmRequest request, HttpServletRequest http) {
        return run(() -> service.confirm(caller, sessionId(http), request.code()));
    }

    @PostMapping("/account/email-change/cancel")
    public ResponseEntity<?> cancelOwn(@AuthenticationPrincipal AppPrincipal caller, HttpServletRequest http) {
        return run(() -> service.cancelOwn(caller, sessionId(http)));
    }

    @PostMapping("/account/email-change/reconcile")
    public ResponseEntity<?> reconcileOwn(@AuthenticationPrincipal AppPrincipal caller, HttpServletRequest http) {
        return run(() -> service.reconcile(caller, sessionId(http), null));
    }

    /**
     * Starts an explicit step-up for the signed-in holder: a forced fresh authentication bound to this account and session. The browser is
     * redirected to the provider; the callback keeps the provider tokens only if the same account signs in again. This is a navigation, which
     * cannot send the expected-account header, so the page names its account in {@code account}: if that is missing or is not the signed-in
     * account, or the request did not come from the application's own page, nothing is started and the browser goes back to the email page.
     */
    @GetMapping("/account/email-change/step-up")
    public ResponseEntity<Void> stepUp(@AuthenticationPrincipal AppPrincipal caller, @RequestParam(name = "account", required = false) String account,
                                       HttpServletRequest http) {
        UUID sessionId = sessionId(http);
        if (sessionId == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        String secret = SessionCookies.presentedSecret(http).orElse(null);
        String attempt = SessionCookies.presentedAttempt(http).orElse(null);   // the one this request authenticated with; never written here
        if (secret == null || attempt == null || !HostedAuthEndpoints.sameOrigin(http) || !caller.userId().toString().equals(account)) {
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, HostedLoginService.STEP_UP_RETURN)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        }
        HostedLoginService.Started started = login.startStepUp(caller.userId(), sessionId, secret, attempt);
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, started.authorizationUrl().toString())
                .header(HttpHeaders.SET_COOKIE, SessionCookies.binder(started.binderCookieValue()).toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }

    // ---- the Admin's change for an Employee or the Payroll Officer -----------------------------------------------------

    @GetMapping("/employees/{employeeId}/access/email-change")
    public ResponseEntity<?> viewFor(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId) {
        return run(() -> service.viewFor(caller, employeeId));
    }

    @PostMapping("/employees/{employeeId}/access/email-change")
    public ResponseEntity<?> startFor(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId, @RequestBody ChangeRequest request) {
        return run(() -> service.startFor(caller, employeeId, request.newEmail()));
    }

    @PostMapping("/employees/{employeeId}/access/email-change/cancel")
    public ResponseEntity<?> cancelFor(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId) {
        return run(() -> service.cancelFor(caller, employeeId));
    }

    @PostMapping("/employees/{employeeId}/access/email-change/reconcile")
    public ResponseEntity<?> reconcileFor(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId) {
        return run(() -> service.reconcile(caller, null, employeeId));
    }

    // ---- shared -------------------------------------------------------------------------------------------------------

    /** The session the filter authenticated this request with. */
    private static UUID sessionId(HttpServletRequest request) {
        HostedSessionFilter.HostedSession s = (HostedSessionFilter.HostedSession) request.getAttribute(HostedSessionFilter.SESSION_ATTRIBUTE);
        return s == null ? null : s.resolved().sessionId();
    }

    private ResponseEntity<?> run(java.util.function.Supplier<AccountEmailChangeService.View> action) {
        try {
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(action.get());
        } catch (AccountEmailChangeService.StepFailed e) {
            Failure f = e.failure();
            HttpStatus status = f == Failure.CODE_INVALID ? HttpStatus.BAD_REQUEST : f == Failure.ACCESS_DENIED ? HttpStatus.FORBIDDEN : HttpStatus.BAD_GATEWAY;
            String detail = f == Failure.ACCESS_DENIED ? "Sign in again to verify your identity, then enter the code." : f.message();
            return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(GlobalExceptionHandler.problem(status, "Login email change", detail, null));
        }
    }
}
