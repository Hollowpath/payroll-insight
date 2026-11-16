package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.ComparisonView;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.RevisionsView;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.RunActionView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.LocalDate;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Draft payroll runs: prepare, calculate or recalculate, list revisions and compare two. The Payroll Officer prepares and
 * calculates; the Admin and the Officer read; an Employee has no access, and the Admin cannot prepare or calculate.
 * Submit, send-back, approve, reopen and payment are not part of this step.
 */
@RestController
@RequestMapping("/api/payroll/runs")
@Tag(name = "Payroll runs (Draft)")
class PayrollRunController {
    private final PayrollRunService service;

    PayrollRunController(PayrollRunService service) {
        this.service = service;
    }

    record PrepareRunRequest(LocalDate intendedPaymentDate) {}

    @PostMapping("/{month}")
    @PreAuthorize("hasRole('PAYROLL_OFFICER')")
    @Operation(summary = "Prepare the Draft run for a wage month (Payroll Officer only)",
            description = "Month is YYYY-MM within 2026. The intended payment date must fall inside the month (D-56) and "
                    + "every earlier month must be Paid. An optional Idempotency-Key replays the stored response.")
    ResponseEntity<RunActionView> prepare(@AuthenticationPrincipal AppPrincipal principal, @PathVariable String month,
                                          @RequestBody PrepareRunRequest request,
                                          @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.status(201).body(service.prepare(month, request.intendedPaymentDate(), principal.userId(),
                principal.asActor(), idempotencyKey));
    }

    @PostMapping("/{month}/calculate")
    @PreAuthorize("hasRole('PAYROLL_OFFICER')")
    @Operation(summary = "Calculate or recalculate a Draft run into a new immutable revision (Payroll Officer only)",
            description = "The previous revision is marked superseded and kept. An optional Idempotency-Key replays the "
                    + "stored response without creating another revision.")
    ResponseEntity<RunActionView> calculate(@AuthenticationPrincipal AppPrincipal principal, @PathVariable String month,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.status(201).body(service.calculate(month, principal.userId(), principal.asActor(), idempotencyKey));
    }

    @GetMapping("/{month}/revisions")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "The run and its revisions with checksums, counts and whole-run totals (Admin and Payroll Officer)")
    RevisionsView revisions(@PathVariable String month) {
        return service.revisions(month);
    }

    @GetMapping("/{month}/compare/{a}/{b}")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Compare two revisions of a run, per employee (Admin and Payroll Officer)")
    ComparisonView compare(@PathVariable String month, @PathVariable int a, @PathVariable int b) {
        return service.compare(month, a, b);
    }
}
