package com.portfolio.hrpayroll.overtime;

import com.portfolio.hrpayroll.overtime.OvertimeViews.OvertimeEntryView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Employees and the Payroll Officer (acting as an employee) submit and list their own overtime. The Admin cannot. */
@RestController
@Tag(name = "Overtime")
class OvertimeController {
    /** minutes is a decimal only so a fractional value is refused with a field error rather than silently truncated. */
    record SubmitOvertime(@NotNull LocalDate workDate, @NotNull BigDecimal minutes,
                          @NotBlank @Size(max = 500) String reason) {}

    /** The decision note: optional (trimmed, at most 500 characters) on approval, required on rejection. */
    record OvertimeDecision(String reason) {}

    private final OvertimeService overtime;
    private final OvertimeDecisionService decisions;

    OvertimeController(OvertimeService overtime, OvertimeDecisionService decisions) {
        this.overtime = overtime;
        this.decisions = decisions;
    }

    @GetMapping("/api/overtime/approvals")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Overtime entries you may decide (default PENDING, or status=ALL) and the pending count",
            description = "The Payroll Officer sees Employees' entries; the Admin sees the Payroll Officer's. No pay amounts.")
    OvertimeViews.OvertimeApprovalsView approvals(@AuthenticationPrincipal AppPrincipal p,
                                                  @RequestParam(required = false) String status) {
        // Only an absent parameter defaults to PENDING; an explicitly empty or unknown value is refused, not defaulted.
        boolean pendingOnly;
        if (status == null || "PENDING".equalsIgnoreCase(status)) {
            pendingOnly = true;
        } else if ("ALL".equalsIgnoreCase(status)) {
            pendingOnly = false;
        } else {
            throw new com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException("status",
                    "Use PENDING or ALL.");
        }
        return decisions.approvals(p, pendingOnly);
    }

    @PostMapping("/api/overtime/approvals/{id}/approve")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Approve a pending overtime entry (the reservation stays; rechecks run in the transaction)",
            description = "409 when the entry is not pending, the calendar year is not Complete, or the date, classification, "
                    + "salary or payroll month no longer qualify.")
    OvertimeViews.OvertimeApprovalView approve(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id,
                                               @RequestBody(required = false) OvertimeDecision body) {
        return decisions.decide(p, id, true, body == null ? null : body.reason());
    }

    @PostMapping("/api/overtime/approvals/{id}/reject")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Reject a pending overtime entry (releases the date and the monthly reservation)",
            description = "A trimmed reason of at most 500 characters is required. Possible while the calendar is Draft.")
    OvertimeViews.OvertimeApprovalView reject(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id,
                                              @RequestBody(required = false) OvertimeDecision body) {
        return decisions.decide(p, id, false, body == null ? null : body.reason());
    }

    @PostMapping("/api/overtime/requests")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Submit a normal-day overtime entry (whole minutes, pending until decided)",
            description = "400 with field errors for a date, minutes or reason problem; 409 when the calendar year is not "
                    + "Complete, the classification or salary is unsupported, the date already has a live entry, the "
                    + "payroll month is locked or the monthly limit would be exceeded.")
    ResponseEntity<OvertimeEntryView> submit(@AuthenticationPrincipal AppPrincipal p,
                                             @Valid @RequestBody SubmitOvertime body) {
        return ResponseEntity.status(201).body(overtime.submit(p, body.workDate(), body.minutes(), body.reason()));
    }

    @GetMapping("/api/overtime/my/requests")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Your own overtime entries (hours and status only; no pay amounts)")
    List<OvertimeEntryView> mine(@AuthenticationPrincipal AppPrincipal p) {
        return overtime.listOwn(p.employeeId());
    }
}
