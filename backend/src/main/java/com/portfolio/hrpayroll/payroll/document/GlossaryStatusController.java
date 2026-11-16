package com.portfolio.hrpayroll.payroll.document;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Read-only glossary status for the Admin's company payroll page. There is no write path. */
@RestController
@Tag(name = "Payslip glossary")
class GlossaryStatusController {
    private final GlossaryService glossaries;

    GlossaryStatusController(GlossaryService glossaries) {
        this.glossaries = glossaries;
    }

    @GetMapping("/api/payroll/glossary-status")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Whether a reviewed payslip glossary has been released and verifies (Admin only, read only)",
            description = "released is false until the owner supplies a reviewed release; payslip generation stays blocked until then.")
    GlossaryService.Status status() {
        return glossaries.status();
    }
}
