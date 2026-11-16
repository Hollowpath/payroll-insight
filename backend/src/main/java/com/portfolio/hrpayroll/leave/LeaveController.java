package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.leave.LeaveRequests.Decision;
import com.portfolio.hrpayroll.leave.LeaveRequests.SubmitLeave;
import com.portfolio.hrpayroll.leave.LeaveViews.ApprovalsView;
import com.portfolio.hrpayroll.leave.LeaveViews.Balance;
import com.portfolio.hrpayroll.leave.LeaveViews.LeaveRequestView;
import com.portfolio.hrpayroll.leave.LeaveViews.Preview;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import com.portfolio.hrpayroll.common.CompanyTime;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Self-service leave (Employee and Payroll Officer: always the caller's own employee record, never an id from the
 * client) and the approvals inbox (Officer decides Employees' requests, Admin decides the Officer's).
 */
@RestController
@Tag(name = "Leave")
class LeaveController {
    private final LeaveService leave;
    private final AllocationService allocations;
    private final CompanyTime companyTime;

    LeaveController(LeaveService leave, AllocationService allocations, CompanyTime companyTime) {
        this.leave = leave;
        this.allocations = allocations;
        this.companyTime = companyTime;
    }

    @GetMapping("/api/leave/my/balance")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Own annual-leave balance for a calendar year (entitlement, used, reserved, available)")
    Balance balance(@AuthenticationPrincipal AppPrincipal p, @RequestParam(required = false) Integer year) {
        return allocations.balance(p.employeeId(), year != null ? year : companyTime.today().getYear());
    }

    @GetMapping("/api/leave/my/requests")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Own leave requests, newest first")
    List<LeaveRequestView> mine(@AuthenticationPrincipal AppPrincipal p) {
        return leave.mine(p);
    }

    @GetMapping("/api/leave/preview")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Working days a request would count, and the balance after it (reserves nothing)")
    Preview preview(@AuthenticationPrincipal AppPrincipal p, @RequestParam LeaveType leaveType,
                    @RequestParam LocalDate startDate, @RequestParam LocalDate endDate) {
        return leave.preview(p, leaveType, startDate, endDate);
    }

    @PostMapping("/api/leave/requests")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Submit an annual or unpaid leave request (reserves annual days while pending)")
    ResponseEntity<LeaveRequestView> submit(@AuthenticationPrincipal AppPrincipal p, @Valid @RequestBody SubmitLeave body) {
        LeaveRequestView created = leave.submit(p, body.leaveType(), body.startDate(), body.endDate(), body.reason());
        return ResponseEntity.status(201).body(created);
    }

    @PostMapping("/api/leave/requests/{id}/cancel")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Cancel your own pending request (releases the reservation)")
    LeaveRequestView cancel(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id) {
        return leave.cancel(p, id);
    }

    @GetMapping("/api/leave/requests")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Management listing: Admin sees every request, Payroll Officer sees Employees' requests")
    List<LeaveRequestView> management(@AuthenticationPrincipal AppPrincipal p,
                                      @RequestParam(required = false) LeaveStatus status) {
        return leave.management(p, status);
    }

    @GetMapping("/api/approvals")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Approvals inbox: requests you may decide (default PENDING) and the pending count")
    ApprovalsView approvals(@AuthenticationPrincipal AppPrincipal p,
                            @RequestParam(defaultValue = "PENDING") String status) {
        return leave.approvals(p, "ALL".equalsIgnoreCase(status) ? null : LeaveStatus.valueOf(status.toUpperCase()));
    }

    @PostMapping("/api/approvals/{id}/approve")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Approve a pending request (reserved days become used, exactly once)")
    LeaveRequestView approve(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id,
                             @Valid @RequestBody(required = false) Decision body) {
        return leave.decide(p, id, true, body == null ? null : body.reason());
    }

    @PostMapping("/api/approvals/{id}/reject")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Reject a pending request (releases the reservation)")
    LeaveRequestView reject(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id,
                            @Valid @RequestBody(required = false) Decision body) {
        return leave.decide(p, id, false, body == null ? null : body.reason());
    }
}
