package com.portfolio.hrpayroll.payroll.document;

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
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Payslip documents")
class PayslipDocumentController {
    private final PayslipDocumentService service;

    PayslipDocumentController(PayslipDocumentService service) {
        this.service = service;
    }

    @GetMapping("/api/me/payslips/{runId}/document")
    @PreAuthorize("hasAnyRole('EMPLOYEE','PAYROLL_OFFICER')")
    @Operation(summary = "Download the caller's own issued payslip PDF (Paid months only)",
            description = "404 for an unpaid month, another employee's run or an unknown id; 409 while the document is still being prepared. Never cached.")
    ResponseEntity<byte[]> download(@AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID runId) {
        PayslipDocumentService.Download d = service.download(principal.employeeId(), runId, principal.asActor());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"payslip-" + d.wageMonth() + ".pdf\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(d.bytes());
    }
}
