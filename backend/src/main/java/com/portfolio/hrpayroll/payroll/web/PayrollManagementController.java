package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.CompanyChangeView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EmployeeBreakdownView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.NetPayChangeView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipList;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.PayslipExplanationView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.RunDetailView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.RunListView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Payroll management views for the Admin and the Payroll Officer, and the Employee's own Paid-only payslip data. Read-only.
 * The Employee (and the Officer acting as an employee) can reach only {@code /api/me/payslips}; the payslip PDF document is
 * a later step.
 */
@RestController
@Tag(name = "Payroll views")
class PayrollManagementController {
    private final PayrollManagementService service;
    private final PayslipExplanationService explanations;

    PayrollManagementController(PayrollManagementService service, PayslipExplanationService explanations) {
        this.service = service;
        this.explanations = explanations;
    }

    @GetMapping("/api/payroll/runs")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "All payroll runs with status, counts and whole-run totals (Admin and Payroll Officer)")
    RunListView list() {
        return service.list();
    }

    @GetMapping("/api/payroll/runs/{month}")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "One run with its per-employee lines (Admin and Payroll Officer)",
            description = "Shows the approved revision when there is one, else the current one. A BLOCKED employee has a reason code and no amount.")
    RunDetailView detail(@PathVariable String month) {
        return service.detail(month);
    }

    @GetMapping("/api/payroll/runs/{month}/change-from/{comparisonMonth}")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "\"What changed in this month's company payroll?\": one run minus another, as the run page displays them (Admin and Payroll Officer)",
            description = "Read-only, from the saved displayed revisions. A run with no saved revision gives a non-comparable result with no figures; nothing is estimated. No AI model is called.")
    CompanyChangeView companyChange(@PathVariable String month, @PathVariable String comparisonMonth) {
        return service.companyChange(month, comparisonMonth);
    }

    @GetMapping("/api/payroll/runs/{month}/employees/{employeeId}")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "One employee's full breakdown with the stored intermediates and component lines (Admin and Payroll Officer)",
            description = "The Admin sees the full identity number, the Officer a masked one (D-20).")
    EmployeeBreakdownView breakdown(@AuthenticationPrincipal AppPrincipal principal, @PathVariable String month, @PathVariable UUID employeeId) {
        return service.breakdown(month, employeeId, principal.role());
    }

    @GetMapping("/api/payroll/runs/{month}/summary.csv")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "The Approved or Paid run's summary as CSV (Admin and Payroll Officer)",
            description = "409 until the run is Approved. Identity is the last four digits only; text cells are neutralized against formula injection.")
    ResponseEntity<byte[]> csv(@PathVariable String month) {
        byte[] body = PayrollManagementService.bytes(service.csv(month));
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"payroll-" + month + ".csv\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(body);
    }

    @GetMapping("/api/me/payslips")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "The caller's own Paid months (Employee, and the Officer as an employee)")
    OwnPayslipList ownPayslips(@AuthenticationPrincipal AppPrincipal principal) {
        return service.ownPayslips(principal.employeeId());
    }

    @GetMapping("/api/me/payslips/{runId}")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "The caller's own Paid month in detail",
            description = "An unpaid month, another employee's run and an unknown id all return the same 404 (AC-VIS-1).")
    OwnPayslipView ownPayslip(@AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID runId) {
        return service.ownPayslip(principal.employeeId(), runId);
    }

    @GetMapping("/api/me/payslips/{runId}/explanation")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "\"Explain my pay\" for the caller's own Paid month: the saved breakdown, the job state and any saved result (never calls a provider)",
            description = "Read-only, from the saved approved revision and the durable explanation record. jobState is UNAVAILABLE (the worker or the provider is disabled), NOT_REQUESTED, QUEUED, SUCCEEDED or FALLBACK. An unpaid month, another employee's run, a run with no result for the caller and an unknown id all return the same 404.")
    PayslipExplanationView ownPayslipExplanation(@AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID runId) {
        return explanations.status(principal.employeeId(), runId);
    }

    @PostMapping("/api/me/payslips/{runId}/explanation")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Queue \"Explain my pay\" for the caller's own Paid month (idempotent; the provider is called later, by the worker)",
            description = "202 with jobState QUEUED when the explanation is queued or still queued; 200 with the saved result when it already finished, or with jobState UNAVAILABLE when the worker or the provider is disabled (nothing is queued). A repeat or concurrent POST never queues a second record. The same neutral 404 as the GET for an unpaid, unknown or other employee's run. In hosted mode the origin and CSRF checks apply like any POST.")
    ResponseEntity<PayslipExplanationView> requestOwnPayslipExplanation(@AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID runId) {
        PayslipExplanationView v = explanations.request(principal.employeeId(), runId);
        return ResponseEntity.status(PayslipExplanationService.QUEUED.equals(v.jobState()) ? 202 : 200)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").body(v);
    }

    @GetMapping("/api/me/payslips/{runId}/compare/{comparisonRunId}")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "\"Why did my net pay change?\": the selected Paid month minus another of the caller's own Paid months (no AI model is called)",
            description = "Read-only, from the saved approved revisions. If either month is unknown, unpaid or not the caller's, or both are the same run, the same 404 is returned with no figures.")
    NetPayChangeView ownNetPayChange(@AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID runId, @PathVariable UUID comparisonRunId) {
        return service.ownNetPayChange(principal.employeeId(), runId, comparisonRunId);
    }
}
