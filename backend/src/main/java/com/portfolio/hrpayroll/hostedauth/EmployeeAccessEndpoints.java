package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * The Admin's sign-in access controls on an Employee record (hosted mode only; see {@link EmployeeAccessService}). Not a stereotype
 * bean, like {@link IdentityLinkEndpoints}; the hosted configuration registers it. The URL rules require the Admin role before this
 * runs, and the service checks it again and audits a refusal. No response contains an address, a subject or provider text.
 */
@RequestMapping("/api/employees/{employeeId}/access")
public class EmployeeAccessEndpoints {
    public record RevokeRequest(String reason) {}

    private final EmployeeAccessService access;

    public EmployeeAccessEndpoints(EmployeeAccessService access) {
        this.access = access;
    }

    @GetMapping
    public ResponseEntity<?> view(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId) {
        try {
            return ok(access.view(caller, employeeId));
        } catch (EmployeeAccessService.Refused e) {
            return forbidden();
        }
    }

    @PostMapping("/invitation")
    public ResponseEntity<?> invite(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId) {
        try {
            return ok(access.invite(caller, employeeId));
        } catch (EmployeeAccessService.Refused e) {
            return forbidden();
        } catch (EmployeeAccessService.SendFailed e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(GlobalExceptionHandler.problem(HttpStatus.BAD_GATEWAY, "Invitation not sent", e.failure().message(), null));
        }
    }

    @PostMapping("/cancel")
    public ResponseEntity<?> cancel(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId, @RequestBody(required = false) RevokeRequest request) {
        try {
            return ok(access.cancel(caller, employeeId, request == null ? null : request.reason()));
        } catch (EmployeeAccessService.Refused e) {
            return forbidden();
        }
    }

    @PostMapping("/revoke")
    public ResponseEntity<?> revoke(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId, @RequestBody(required = false) RevokeRequest request) {
        try {
            return ok(access.revoke(caller, employeeId, request == null ? null : request.reason()));
        } catch (EmployeeAccessService.Refused e) {
            return forbidden();
        }
    }

    @PostMapping("/suspend")
    public ResponseEntity<?> suspend(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId, @RequestBody(required = false) RevokeRequest request) {
        return run(() -> access.suspend(caller, employeeId, request == null ? null : request.reason()));
    }

    @PostMapping("/reinstate")
    public ResponseEntity<?> reinstate(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId, @RequestBody(required = false) RevokeRequest request) {
        return run(() -> access.reinstate(caller, employeeId, request == null ? null : request.reason()));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<?> resetPassword(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId) {
        return run(() -> access.resetPassword(caller, employeeId));
    }

    @PostMapping("/reconcile")
    public ResponseEntity<?> reconcile(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID employeeId) {
        return run(() -> access.reconcile(caller, employeeId));
    }

    private ResponseEntity<?> run(java.util.function.Supplier<EmployeeAccessService.AccessView> action) {
        try {
            return ok(action.get());
        } catch (EmployeeAccessService.Refused e) {
            return forbidden();
        } catch (EmployeeAccessService.ProviderStepFailed e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(GlobalExceptionHandler.problem(HttpStatus.BAD_GATEWAY, "Sign-in provider step failed", e.failure().message(), null));
        }
    }

    private static ResponseEntity<?> ok(EmployeeAccessService.AccessView view) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(view);
    }

    private static ResponseEntity<?> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(GlobalExceptionHandler.problem(HttpStatus.FORBIDDEN, "Forbidden",
                "This action is not permitted.", null));
    }
}
