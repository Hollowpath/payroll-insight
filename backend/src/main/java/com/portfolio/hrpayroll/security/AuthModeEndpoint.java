package com.portfolio.hrpayroll.security;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The single public GET /api/auth/mode, in every mode: it reports the {@link AuthMode} bean, so it cannot disagree with the security
 * chain or with account creation. Public in both chains; it reveals nothing but the sign-in style.
 */
@RestController
@RequestMapping("/api/auth/mode")
@Tag(name = "Authentication mode")
class AuthModeEndpoint {
    private final AuthMode mode;

    AuthModeEndpoint(AuthMode mode) {
        this.mode = mode;
    }

    @GetMapping
    @Operation(summary = "Reports how users sign in: local or hosted")
    Map<String, String> mode() {
        return Map.of("mode", mode.wireValue());
    }
}
