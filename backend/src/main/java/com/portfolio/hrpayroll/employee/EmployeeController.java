package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.employee.EmployeeRequests.AddSalaryVersionRequest;
import com.portfolio.hrpayroll.employee.ClassificationViews.ClassificationView;
import com.portfolio.hrpayroll.employee.EmployeeRequests.CreateEmployeeRequest;
import com.portfolio.hrpayroll.employee.EmployeeRequests.DeclareClassificationRequest;
import com.portfolio.hrpayroll.employee.EmployeeRequests.UpdateEmployeeRequest;
import com.portfolio.hrpayroll.employee.EmployeeViews.AdminEmployeeSummary;
import com.portfolio.hrpayroll.employee.EmployeeViews.AdminEmployeeView;
import com.portfolio.hrpayroll.employee.EmployeeViews.AuditEntryView;
import com.portfolio.hrpayroll.employee.EmployeeViews.CreatedEmployeeView;
import com.portfolio.hrpayroll.employee.EmployeeViews.OfficerEmployeeSummary;
import com.portfolio.hrpayroll.employee.EmployeeViews.OfficerEmployeeView;
import com.portfolio.hrpayroll.employee.EmployeeViews.PageView;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The response shape depends on the caller's role and is chosen on the server: Admin gets full records, the Payroll
 * Officer gets masked payroll-necessary records, Employees get 403 here and use /api/me/profile instead.
 */
@RestController
@RequestMapping("/api/employees")
@Validated
@Tag(name = "Employees")
class EmployeeController {
    private final EmployeeService service;
    private final ClassificationService classifications;
    /** Whether new accounts are passwordless follows the one authentication mode bean, never a property of its own. */
    private final boolean passwordless;

    EmployeeController(EmployeeService service, ClassificationService classifications, com.portfolio.hrpayroll.security.AuthMode mode) {
        this.service = service;
        this.classifications = classifications;
        this.passwordless = mode == com.portfolio.hrpayroll.security.AuthMode.HOSTED;
    }

    @GetMapping("/{id}/classification")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "An employee's occupational classification (Admin and Payroll Officer)",
            description = "status is NOT_DECLARED when no declaration is in force today. Employees read their own at "
                    + "/api/me/classification and get 403 here.")
    ClassificationView classification(@PathVariable UUID id) {
        return classifications.view(id);
    }

    @PostMapping("/{id}/classification")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Declare an effective-dated occupational classification (Admin only)",
            description = "Append-only; a reason is required. 409 if it would make a pending or approved overtime entry "
                    + "unsupported (nothing is changed) or the date already has a declaration.")
    ResponseEntity<ClassificationView> declareClassification(@AuthenticationPrincipal AppPrincipal principal,
                                                             @PathVariable UUID id,
                                                             @Valid @RequestBody DeclareClassificationRequest request) {
        return ResponseEntity.status(201).body(classifications.declare(id, request, principal.asActor()));
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "List employees (paged)",
            description = "Admin: AdminEmployeeSummary items. Payroll Officer: OfficerEmployeeSummary items "
                    + "(searchable by name or employee number only).")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(oneOf = {
            AdminEmployeeSummaryPage.class, OfficerEmployeeSummaryPage.class})))
    Object list(@AuthenticationPrincipal AppPrincipal principal,
                @RequestParam(required = false) @Size(max = 60) String q,
                @RequestParam(defaultValue = "0") @Min(0) int page,
                @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return principal.role() == Role.ADMIN
                ? service.listForAdmin(q, page, size)
                : service.listForOfficer(q, page, size);
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "View an employee",
            description = "Admin: AdminEmployeeView. Payroll Officer: OfficerEmployeeView (masked identity number, "
                    + "no contact details or date of birth). The 'projection' field names the shape.")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(oneOf = {
            AdminEmployeeView.class, OfficerEmployeeView.class})))
    Object get(@AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID id) {
        return principal.role() == Role.ADMIN ? service.getForAdmin(id) : service.getForOfficer(id);
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Create an employee and login (Admin only)",
            description = "Local mode: generates a one-time initial password returned once in this response; hosted mode: no password "
                    + "is created or returned (initialPassword is null) and the person signs in through a linked provider identity. "
                    + "No email or invitation is sent. At most one Payroll Officer can exist.")
    ResponseEntity<CreatedEmployeeView> create(@AuthenticationPrincipal AppPrincipal principal,
                                               @Valid @RequestBody CreateEmployeeRequest request) {
        CreatedEmployeeView created = passwordless ? service.createPasswordless(request, principal.asActor())
                : service.create(request, principal.asActor());
        return ResponseEntity.created(URI.create("/api/employees/" + created.employee().id()))
                .header("Cache-Control", "no-store").body(created);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Edit an employee (Admin only)",
            description = "Send the 'version' you loaded; a stale version returns 409. Salary changes use the "
                    + "salary-versions endpoint. The role cannot be changed.")
    AdminEmployeeView update(@AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID id,
                             @Valid @RequestBody UpdateEmployeeRequest request) {
        return service.update(id, request, principal.asActor());
    }

    @PostMapping("/{id}/salary-versions")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Add an effective-dated salary (Admin only)",
            description = "History is append-only. effectiveFrom must be the first day of a month, not before the join month.")
    AdminEmployeeView addSalary(@AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID id,
                                @Valid @RequestBody AddSalaryVersionRequest request) {
        return service.addSalaryVersion(id, request, principal.asActor());
    }

    @GetMapping("/{id}/audit")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Recent audit entries for an employee (Admin only)")
    List<AuditEntryView> audit(@PathVariable UUID id, @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return service.auditFor(id, limit);
    }

    /** Named page schemas so OpenAPI can describe the two list shapes. */
    @Schema(name = "AdminEmployeeSummaryPage")
    record AdminEmployeeSummaryPage(List<AdminEmployeeSummary> items, int page, int size, long totalElements,
                                    int totalPages) {}

    @Schema(name = "OfficerEmployeeSummaryPage")
    record OfficerEmployeeSummaryPage(List<OfficerEmployeeSummary> items, int page, int size, long totalElements,
                                      int totalPages) {}
}
