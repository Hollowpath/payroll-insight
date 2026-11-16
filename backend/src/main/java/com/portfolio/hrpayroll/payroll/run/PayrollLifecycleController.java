package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.payroll.run.PayrollLifecycleViews.ApproveRequest;
import com.portfolio.hrpayroll.payroll.run.PayrollLifecycleViews.DeclarationView;
import com.portfolio.hrpayroll.payroll.run.PayrollLifecycleViews.PaymentRequest;
import com.portfolio.hrpayroll.payroll.run.PayrollLifecycleViews.ReadinessView;
import com.portfolio.hrpayroll.payroll.run.PayrollLifecycleViews.ReasonRequest;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.RunActionView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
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
 * The payroll lifecycle endpoints. Actors: the Payroll Officer declares the month-end inputs and submits; the Admin declares
 * the unsupported wage items and sends back, approves, reopens and records payment. The Admin cannot submit and the Officer
 * cannot approve or record payment. Every transition requires an {@code Idempotency-Key} header.
 */
@RestController
@RequestMapping("/api/payroll/runs/{month}")
@Tag(name = "Payroll lifecycle")
class PayrollLifecycleController {
    private final PayrollLifecycleService service;

    PayrollLifecycleController(PayrollLifecycleService service) {
        this.service = service;
    }

    @GetMapping("/readiness")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Readiness checks for a wage month (Admin and Payroll Officer)")
    ReadinessView readiness(@PathVariable String month) {
        return service.readiness(month);
    }

    @PostMapping("/declarations/month-end-inputs")
    @PreAuthorize("hasRole('PAYROLL_OFFICER')")
    @Operation(summary = "The Officer's audited month-end input declaration for the current revision (D-85)")
    ResponseEntity<DeclarationView> monthEndInputs(@AuthenticationPrincipal AppPrincipal p, @PathVariable String month) {
        return ResponseEntity.status(201).body(service.declare(month, "MONTH_END_INPUTS", p.userId(), p.role().name(), p.asActor()));
    }

    @PostMapping("/declarations/unsupported-wage-items")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "The Admin's declaration that no unsupported wage item applies, for the current revision (D-71)")
    ResponseEntity<DeclarationView> unsupportedWageItems(@AuthenticationPrincipal AppPrincipal p, @PathVariable String month) {
        return ResponseEntity.status(201).body(service.declare(month, "UNSUPPORTED_WAGE_ITEMS", p.userId(), p.role().name(), p.asActor()));
    }

    @PostMapping("/submit")
    @PreAuthorize("hasRole('PAYROLL_OFFICER')")
    @Operation(summary = "Submit the Draft run (Payroll Officer only; Idempotency-Key required)")
    RunActionView submit(@AuthenticationPrincipal AppPrincipal p, @PathVariable String month,
                         @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return service.submit(month, p.userId(), p.asActor(), key);
    }

    @PostMapping("/send-back")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Send a Submitted run back to Draft with a reason (Admin only; Idempotency-Key required)")
    RunActionView sendBack(@AuthenticationPrincipal AppPrincipal p, @PathVariable String month, @RequestBody ReasonRequest body,
                           @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return service.sendBack(month, body.reason(), p.userId(), p.asActor(), key);
    }

    @PostMapping("/approve")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Approve the Submitted run's reviewed revision and create the wage-register record (Admin only; Idempotency-Key required)")
    RunActionView approve(@AuthenticationPrincipal AppPrincipal p, @PathVariable String month, @RequestBody ApproveRequest body,
                          @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return service.approve(month, body.reviewedRevisionNo(), p.userId(), p.asActor(), key);
    }

    @PostMapping("/reopen")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Reopen an Approved, unpaid run to Draft with a reason (Admin only; Idempotency-Key required)")
    RunActionView reopen(@AuthenticationPrincipal AppPrincipal p, @PathVariable String month, @RequestBody ReasonRequest body,
                         @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return service.reopen(month, body.reason(), p.userId(), p.asActor(), key);
    }

    @PostMapping("/record-payment")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Record the external payment of an Approved run (Admin only; Idempotency-Key required)")
    RunActionView recordPayment(@AuthenticationPrincipal AppPrincipal p, @PathVariable String month, @RequestBody PaymentRequest body,
                                @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return service.recordPayment(month, body.actualPaymentDate(), body.reference(), p.userId(), p.asActor(), key);
    }
}
