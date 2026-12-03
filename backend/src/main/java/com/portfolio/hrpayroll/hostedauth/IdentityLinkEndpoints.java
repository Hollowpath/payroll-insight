package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Admin link management for Employee accounts. Not a stereotype bean (see {@link IdentityLinkStore}); only a test marks it as a
 * controller. No response ever contains a subject. The security chain requires authentication; the role and target rules, and the
 * audit of refusals, are in {@link EmployeeIdentityLinks} so that a refused Officer or Employee is audited too.
 */
@RequestMapping("/api/identity-links")
public class IdentityLinkEndpoints {
    public record LinkRequest(UUID userId, String subject) {}
    public record RevokeRequest(String reason) {}

    private final EmployeeIdentityLinks links;

    public IdentityLinkEndpoints(EmployeeIdentityLinks links) {
        this.links = links;
    }

    @PostMapping
    public ResponseEntity<?> link(@AuthenticationPrincipal AppPrincipal caller, @RequestBody LinkRequest request) {
        if (request == null || request.userId() == null) return bad();
        try {
            links.link(caller, request.userId(), request.subject());
        } catch (EmployeeIdentityLinks.Refused e) {
            return forbidden();
        }
        return ResponseEntity.status(HttpStatus.CREATED).header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of("userId", request.userId(), "status", "ACTIVE"));
    }

    @PostMapping("/{userId}/revoke")
    public ResponseEntity<?> revoke(@AuthenticationPrincipal AppPrincipal caller, @PathVariable UUID userId, @RequestBody RevokeRequest request) {
        try {
            links.revoke(caller, userId, request == null ? null : request.reason());
        } catch (EmployeeIdentityLinks.Refused e) {
            return forbidden();
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of("userId", userId, "status", "REVOKED"));
    }

    private static ResponseEntity<?> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(GlobalExceptionHandler.problem(HttpStatus.FORBIDDEN, "Forbidden",
                "This action is not permitted.", null));
    }

    private static ResponseEntity<?> bad() {
        return ResponseEntity.badRequest().body(GlobalExceptionHandler.problem(HttpStatus.BAD_REQUEST, "Validation failed", "Missing account.", null));
    }
}
