package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.leave.SubstituteHolidayService.SubstituteView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Per-employee substitute holidays (D-62, D-66). The Admin schedules and reschedules; the Payroll Officer reads every
 * entitlement; an Employee (or the Officer as an employee) reads only their own. There is no other route to another
 * employee's entitlement.
 */
@RestController
@Tag(name = "Substitute holidays")
class SubstituteHolidayController {
    private final SubstituteHolidayService substitutes;

    SubstituteHolidayController(SubstituteHolidayService substitutes) {
        this.substitutes = substitutes;
    }

    @GetMapping("/api/substitute-holidays")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Every substitute-holiday entitlement (Admin and Payroll Officer), optionally by employee or status")
    List<SubstituteView> list(@RequestParam(required = false) UUID employeeId, @RequestParam(required = false) String status) {
        return substitutes.list(employeeId, status == null || status.isBlank() ? null : status.trim().toUpperCase());
    }

    @PostMapping("/api/substitute-holidays/{id}/schedule")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Schedule or reschedule a substitute day (Admin only, audited, the employee is notified)")
    SubstituteView schedule(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id,
                            @Valid @RequestBody LeaveRequests.ScheduleSubstitute body) {
        return substitutes.schedule(id, body.scheduledDate(), body.version(), p.asActor());
    }

    @GetMapping("/api/leave/my/substitute-holidays")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "The caller's own substitute-holiday entitlements (read-only)")
    List<SubstituteView> mine(@AuthenticationPrincipal AppPrincipal p) {
        return substitutes.listOwn(p.employeeId());
    }
}
