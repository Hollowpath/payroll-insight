package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.employee.EmployeeViews.SelfProfileView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/me")
@Tag(name = "Current user")
class MeController {
    private final MeService meService;
    private final EmployeeService employeeService;
    private final ClassificationService classifications;

    MeController(MeService meService, EmployeeService employeeService, ClassificationService classifications) {
        this.meService = meService;
        this.employeeService = employeeService;
        this.classifications = classifications;
    }

    @GetMapping("/classification")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Own occupational classification (read-only; the Admin has no employee record)",
            description = "status is NOT_DECLARED when none is in force today. An employee can read only their own.")
    ClassificationViews.ClassificationView classification(@AuthenticationPrincipal AppPrincipal principal) {
        return classifications.view(principal.employeeId());
    }

    @GetMapping
    @Operation(summary = "Who am I (role and display name, for navigation)")
    MeView me(@AuthenticationPrincipal AppPrincipal principal) {
        return meService.forUser(principal.userId());
    }

    @GetMapping("/profile")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Own profile (Employee and Payroll Officer; the Admin has no employee profile)",
            description = "Identity number is masked. There is no endpoint for editing your own profile.")
    SelfProfileView profile(@AuthenticationPrincipal AppPrincipal principal) {
        return employeeService.selfProfile(principal.employeeId());
    }
}
