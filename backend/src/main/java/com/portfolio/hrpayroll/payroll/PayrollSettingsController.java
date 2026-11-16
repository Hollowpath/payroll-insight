package com.portfolio.hrpayroll.payroll;

import com.portfolio.hrpayroll.payroll.PayrollSettingsRequests.DeclareForfeiturePolicyRequest;
import com.portfolio.hrpayroll.payroll.PayrollSettingsRequests.SaveSettingsRequest;
import com.portfolio.hrpayroll.payroll.PayrollSettingsViews.ForfeiturePolicyView;
import com.portfolio.hrpayroll.payroll.PayrollSettingsViews.SettingsView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payroll")
@Tag(name = "Payroll company settings")
class PayrollSettingsController {
    private final PayrollSettingsService service;

    PayrollSettingsController(PayrollSettingsService service) {
        this.service = service;
    }

    @GetMapping("/settings")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Company payroll settings (Admin and Payroll Officer)",
            description = "status is NOT_CONFIGURED until an Admin saves them. Employees have no access.")
    SettingsView settings() {
        return service.settings();
    }

    @PutMapping("/settings")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Create or change the employer name and the one work jurisdiction (Admin only)",
            description = "Omit version to create; otherwise it must equal the current version (409 if it changed).")
    SettingsView save(@AuthenticationPrincipal AppPrincipal principal, @Valid @RequestBody SaveSettingsRequest request) {
        return service.save(request, principal.asActor());
    }

    @GetMapping("/forfeiture-policy")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "The 2026 s.60D(2) forfeiture-policy declaration (Admin and Payroll Officer)")
    ForfeiturePolicyView forfeiturePolicy() {
        return service.forfeiturePolicy();
    }

    @PostMapping("/forfeiture-policy")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Declare the 2026 forfeiture policy once (Admin only)",
            description = "Immutable: a second declaration, with the same or the opposite value, is a 409.")
    ResponseEntity<ForfeiturePolicyView> declare(@AuthenticationPrincipal AppPrincipal principal,
                                                 @Valid @RequestBody DeclareForfeiturePolicyRequest request) {
        return ResponseEntity.status(201).body(service.declareForfeiturePolicy(request.applies(), principal.asActor()));
    }
}
