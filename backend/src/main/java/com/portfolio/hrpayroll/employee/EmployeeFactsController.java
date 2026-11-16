package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.employee.EmployeeFactsRequests.DeclareContributionHistoryRequest;
import com.portfolio.hrpayroll.employee.EmployeeFactsRequests.DeclareJurisdictionRequest;
import com.portfolio.hrpayroll.employee.EmployeeFactsRequests.DeclareTaxProfileRequest;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.ContributionHistoryView;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.JurisdictionView;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.TaxProfileView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Payroll declarations per employee. The Admin writes; the Admin and the Payroll Officer read any employee's; an
 * Employee or the Payroll Officer reads only their own under /api/me (the Admin has no employee record). No view
 * contains an identity number, contact or bank detail.
 */
@RestController
@Tag(name = "Employee payroll declarations")
class EmployeeFactsController {
    private final EmployeeFactsService service;

    EmployeeFactsController(EmployeeFactsService service) {
        this.service = service;
    }

    // ---- work jurisdiction ---------------------------------------------------------------------------------

    @GetMapping("/api/employees/{id}/jurisdiction")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "An employee's declared work jurisdiction (Admin and Payroll Officer)",
            description = "status is NOT_DECLARED when none is in force today.")
    JurisdictionView jurisdiction(@PathVariable UUID id) {
        return service.jurisdiction(id);
    }

    @PostMapping("/api/employees/{id}/jurisdiction")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Declare an effective-dated work jurisdiction (Admin only)",
            description = "Append-only; a reason is required; 409 if the date already has a declaration.")
    ResponseEntity<JurisdictionView> declareJurisdiction(@AuthenticationPrincipal AppPrincipal principal,
                                                         @PathVariable UUID id,
                                                         @Valid @RequestBody DeclareJurisdictionRequest request) {
        return ResponseEntity.status(201).body(service.declareJurisdiction(id, request, principal.asActor()));
    }

    @GetMapping("/api/me/jurisdiction")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Own declared work jurisdiction (read-only)")
    JurisdictionView ownJurisdiction(@AuthenticationPrincipal AppPrincipal principal) {
        return service.jurisdiction(principal.employeeId());
    }

    // ---- tax profile ---------------------------------------------------------------------------------------

    @GetMapping("/api/employees/{id}/tax-declaration")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "An employee's declared tax profile (Admin and Payroll Officer)",
            description = "status is NOT_DECLARED when none is in force today.")
    TaxProfileView taxProfile(@PathVariable UUID id) {
        return service.taxProfile(id);
    }

    @PostMapping("/api/employees/{id}/tax-declaration")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Record an effective-dated tax-profile declaration (Admin only)",
            description = "Every item must be sent (YES, NO or NOT_DECLARED). Append-only; a reason is required; "
                    + "400 for contradictory combinations; 409 if the date already has a declaration.")
    ResponseEntity<TaxProfileView> declareTaxProfile(@AuthenticationPrincipal AppPrincipal principal,
                                                     @PathVariable UUID id,
                                                     @Valid @RequestBody DeclareTaxProfileRequest request) {
        return ResponseEntity.status(201).body(service.declareTaxProfile(id, request, principal.asActor()));
    }

    @GetMapping("/api/me/tax-declaration")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Own declared tax profile (read-only)")
    TaxProfileView ownTaxProfile(@AuthenticationPrincipal AppPrincipal principal) {
        return service.taxProfile(principal.employeeId());
    }

    // ---- Act 4 / Act 800 contribution history --------------------------------------------------------------

    @GetMapping("/api/employees/{id}/contribution-history")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "An employee's Act 4 and Act 800 contribution history (Admin and Payroll Officer)",
            description = "Both schemes are always listed; a scheme with nothing in force is NOT_DECLARED.")
    ContributionHistoryView contributionHistory(@PathVariable UUID id) {
        return service.contributionHistory(id);
    }

    @PostMapping("/api/employees/{id}/contribution-history")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Declare an effective-dated contribution history for one scheme (Admin only)",
            description = "Exactly one of firstContributionDate or noPriorContribution = true. Append-only; a reason "
                    + "is required; 409 if the scheme and date already have a declaration.")
    ResponseEntity<ContributionHistoryView> declareContributionHistory(
            @AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID id,
            @Valid @RequestBody DeclareContributionHistoryRequest request) {
        return ResponseEntity.status(201).body(service.declareContributionHistory(id, request, principal.asActor()));
    }

    @GetMapping("/api/me/contribution-history")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Own Act 4 and Act 800 contribution history (read-only)")
    ContributionHistoryView ownContributionHistory(@AuthenticationPrincipal AppPrincipal principal) {
        return service.contributionHistory(principal.employeeId());
    }
}
